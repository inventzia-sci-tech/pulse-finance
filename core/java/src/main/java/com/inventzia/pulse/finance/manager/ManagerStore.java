/*
 * SPDX-License-Identifier: AGPL-3.0-or-later OR LicenseRef-Inventzia-Commercial
 * Copyright (c) 2013-2026 Magrino Bini, Paola Apruzzese, Inventzia Science and Technology Ltd.
 *
 * This file is part of pulse-finance.
 *
 * pulse-finance is dual-licensed:
 *   - Under the GNU Affero General Public License v3.0 or later (see LICENSE-AGPL-3.0).
 *   - Under a commercial license (see LICENSE-COMMERCIAL.txt).
 *     Contact operations@inventzia.com.
 */
package com.inventzia.pulse.finance.manager;

import com.inventzia.pulse.finance.schemas.PositionState;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Where one position manager keeps its state for one run, and when it writes it.
 *
 * <h2>One folder per run, never appended across runs</h2>
 *
 * <p>Inside the run's own folder, a subfolder named after the manager:
 *
 * <pre>
 * &lt;run&gt;/&lt;name&gt;/
 *   &lt;name&gt;-checkpoint-start.json   the state this run started from: empty, or resumed
 *   &lt;name&gt;-checkpoint.json         the latest state, replaced atomically; the final one at shutdown
 *   &lt;name&gt;-journal.jsonl           this run's inputs only, starting empty
 *   &lt;name&gt;-states.csv              every published state, for analysis
 * </pre>
 *
 * <p>A restart is a new run with a new folder. It reads its predecessor's latest checkpoint and
 * replays that run's journal past it (non-empty only if the run crashed), then writes what it has
 * into its own folder as its start checkpoint and begins an empty journal. Each checkpoint records
 * the folder it resumed from, so the history is the chain of run folders, and each folder can be
 * audited on its own: its start checkpoint plus its journal reproduce its final checkpoint. The
 * predecessor's folder is only read, never repaired or extended, which is why its journal is opened
 * {@linkplain EventJournal#openReadOnly read-only}.
 *
 * <h2>When it writes</h2>
 *
 * <ul>
 *   <li><b>At start</b>, on the actor's {@code onStartUp}, after the engine has created the run
 *       folder: the start checkpoint, and the same as the first latest one.</li>
 *   <li><b>Every N bookings</b>, if configured, so a crash loses at most the journal tail since.</li>
 *   <li><b>At shutdown</b>, and best-effort on an abort: the final checkpoint.</li>
 * </ul>
 *
 * <h2>Durability is explicit</h2>
 *
 * <p>{@link Durability#PER_EVENT}, the default, forces the journal to disk after every booking
 * before the booking is announced. {@link Durability#AT_CHECKPOINT} forces it only when a checkpoint
 * is written, which is much cheaper and right for a replay that can simply be run again. It is not
 * derived from the run's operating mode, because an actor cannot see that, and a store silently
 * relaxing durability on a guess would be the wrong default to get wrong.
 */
public final class ManagerStore {

    /** When the journal is forced to disk. */
    public enum Durability {
        /** After every booking, before it is announced: nothing announced can be lost. */
        PER_EVENT,
        /**
         * Only when a checkpoint is written. A host failure can lose bookings announced since the
         * last checkpoint, which a replay recovers by running again and a live run cannot.
         */
        AT_CHECKPOINT
    }

    private final String name;
    private final Supplier<Path> runFolder;
    private final Durability durability;
    private final int checkpointEvery;
    private final Path resumeFrom;

    private PositionManager manager;
    private Path folder;
    private EventJournal journal;
    private StateCsv states;
    private long bookingsSinceCheckpoint;
    private long checkpointsWritten;

    private ManagerStore(Builder b) {
        this.name = b.name;
        this.runFolder = b.runFolder;
        this.durability = b.durability;
        this.checkpointEvery = b.checkpointEvery;
        this.resumeFrom = b.resumeFrom;
    }

    /**
     * @param name      the manager's name, which names its subfolder and files. Use the actor's
     *                  registered name, so two managers in one run cannot collide
     * @param runFolder this run's folder, asked for at start: the engine creates it as the run
     *                  initialises, after the store and actor are built. With
     *                  {@code RunRecording}, {@code () -> run.paths().dir()}
     */
    public static Builder builder(String name, Supplier<Path> runFolder) {
        return new Builder(name, runFolder);
    }

    public static final class Builder {
        private final String name;
        private final Supplier<Path> runFolder;
        private Durability durability = Durability.PER_EVENT;
        private int checkpointEvery;
        private Path resumeFrom;

        private Builder(String name, Supplier<Path> runFolder) {
            this.name = requireName(name);
            this.runFolder = Objects.requireNonNull(runFolder, "runFolder");
        }

        public Builder durability(Durability durability) {
            this.durability = Objects.requireNonNull(durability, "durability");
            return this;
        }

        /** Also checkpoint after every {@code n} bookings; 0, the default, only at start and end. */
        public Builder checkpointEvery(int n) {
            if (n < 0) throw new IllegalArgumentException("checkpointEvery must be >= 0, was " + n);
            this.checkpointEvery = n;
            return this;
        }

        /**
         * Resume from the state a previous run left in its folder, the run folder itself rather than
         * the manager's subfolder inside it.
         */
        public Builder resumeFrom(Path previousRunFolder) {
            this.resumeFrom = Objects.requireNonNull(previousRunFolder, "previousRunFolder");
            return this;
        }

        public ManagerStore build() {
            return new ManagerStore(this);
        }
    }

    // ------------------------------------------------------------------
    // The manager
    // ------------------------------------------------------------------

    /**
     * The manager this store persists: empty, or restored from the previous run's folder now.
     *
     * <p>Called once, before the actor is built. Restoring here rather than at start means a run
     * that cannot be resumed fails before its engine starts, and the actor is constructed over
     * books that are already complete.
     */
    public PositionManager openManager() {
        if (manager != null) {
            throw new IllegalStateException("openManager() was already called on this store");
        }
        PositionManager m;
        if (resumeFrom == null) {
            m = new PositionManager();
        } else {
            Path checkpoint = checkpointFile(resumeFrom, name);
            Path previousJournal = journalFile(resumeFrom, name);
            if (!Files.exists(checkpoint)) {
                throw new IllegalStateException("cannot resume from " + resumeFrom + ": it has no "
                        + checkpoint.getFileName() + " under " + name + "/. Was the manager there "
                        + "named '" + name + "'?");
            }
            m = PositionManager.restore(ManagerCheckpoint.readFrom(checkpoint),
                                        EventJournal.openReadOnly(previousJournal));
        }
        m.syncEachBooking(durability == Durability.PER_EVENT);
        this.manager = m;
        return m;
    }

    /** The manager {@link #openManager} produced, so an actor can check it is the one it holds. */
    PositionManager manager() {
        return manager;
    }

    // ------------------------------------------------------------------
    // Lifecycle, driven by PositionManagerActor
    // ------------------------------------------------------------------

    /** Open this run's folder and files, and write the start checkpoint. */
    void start() {
        if (manager == null) {
            throw new IllegalStateException("openManager() must be called before the run starts");
        }
        if (journal != null) {
            return;                      // started already: onStartUp is once per run
        }
        Path run = Objects.requireNonNull(runFolder.get(),
                "the run folder is not known yet: the engine creates it as the run initialises, "
                + "and the store asks for it at start");
        Path dir = run.resolve(name);
        Path journalPath = dir.resolve(name + "-journal.jsonl");
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create " + dir, e);
        }
        if (Files.exists(journalPath)) {
            throw new IllegalStateException(journalPath + " already exists. A run folder holds one "
                    + "run: resuming is a new run with its own folder, never an append to this one.");
        }
        this.folder = dir;
        EventJournal previous = manager.journal().orElse(null);
        this.journal = new EventJournal(journalPath);
        manager.attachJournal(journal);
        if (previous != null) {
            previous.close();            // read-only for a resumed run: closing writes nothing
        }
        this.states = new StateCsv(dir.resolve(name + "-states.csv"));
        ManagerCheckpoint start = capture();
        start.writeTo(startCheckpointFile());
        start.writeTo(checkpointFile());
        checkpointsWritten++;
    }

    /** A booking was made; checkpoint if one is due. */
    void booked(int count) {
        if (journal == null || checkpointEvery == 0) {
            return;
        }
        bookingsSinceCheckpoint += count;
        if (bookingsSinceCheckpoint >= checkpointEvery) {
            checkpoint();
        }
    }

    /** A state reached the bus: record it for analysis. */
    void published(PositionState state) {
        if (states != null) {
            states.append(state);
        }
    }

    /** Write the latest checkpoint now. */
    public void checkpoint() {
        if (journal == null) {
            throw new IllegalStateException("the store has not started: no run folder yet");
        }
        capture().writeTo(checkpointFile());
        bookingsSinceCheckpoint = 0;
        checkpointsWritten++;
    }

    /** The run ended: write the final checkpoint and close everything. */
    void finish() {
        if (journal == null) {
            return;
        }
        try {
            checkpoint();
        } finally {
            closeFiles();
        }
    }

    /**
     * The run was aborted: write what can be written, and never throw.
     *
     * <p>The final checkpoint is still worth having: an essential failure halts the books at the last
     * state arrived at properly, which is exactly the state to resume from once the cause is fixed.
     * If the failure was this store's own I/O, the attempt fails too, and the previous checkpoint
     * plus the journal remain the record.
     */
    void abort() {
        if (journal == null) {
            return;
        }
        try {
            checkpoint();
        } catch (RuntimeException ignored) {
            // Best effort by contract: the abort path must not throw.
        } finally {
            try {
                closeFiles();
            } catch (RuntimeException ignored) {
                // As above.
            }
        }
    }

    private ManagerCheckpoint capture() {
        ManagerCheckpoint c = manager.checkpoint();
        return resumeFrom == null ? c : c.withResumedFrom(resumeFrom.toAbsolutePath().toString());
    }

    private void closeFiles() {
        try {
            if (states != null) states.close();
        } finally {
            if (journal != null) journal.close();
        }
    }

    // ------------------------------------------------------------------
    // Paths
    // ------------------------------------------------------------------

    public String name()                  { return name; }
    public Durability durability()        { return durability; }
    public int checkpointEvery()          { return checkpointEvery; }
    /** The previous run folder this one resumed from, or {@code null}. */
    public Path resumedFrom()             { return resumeFrom; }
    /** This run's manager folder, once started. */
    public Path folder()                  { return folder; }
    public Path checkpointFile()          { return requireFolder().resolve(name + "-checkpoint.json"); }
    public Path startCheckpointFile()     { return requireFolder().resolve(name + "-checkpoint-start.json"); }
    public Path journalFile()             { return requireFolder().resolve(name + "-journal.jsonl"); }
    public Path statesFile()              { return requireFolder().resolve(name + "-states.csv"); }
    public long checkpointsWritten()      { return checkpointsWritten; }
    public long statesWritten()           { return states == null ? 0 : states.rows(); }

    /** The latest checkpoint a manager named {@code name} left in {@code runFolder}. */
    public static Path checkpointFile(Path runFolder, String name) {
        return runFolder.resolve(requireName(name)).resolve(name + "-checkpoint.json");
    }

    /** The journal a manager named {@code name} wrote in {@code runFolder}. */
    public static Path journalFile(Path runFolder, String name) {
        return runFolder.resolve(requireName(name)).resolve(name + "-journal.jsonl");
    }

    private Path requireFolder() {
        if (folder == null) {
            throw new IllegalStateException("the store has not started: no run folder yet");
        }
        return folder;
    }

    private static String requireName(String name) {
        Objects.requireNonNull(name, "name");
        if (name.isBlank() || !name.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("a manager name names a folder and its files, so it "
                    + "must be letters, digits, '.', '_' or '-'; was '" + name + "'");
        }
        return name;
    }
}
