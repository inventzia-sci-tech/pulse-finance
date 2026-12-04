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

import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.datum.DatumCodec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * An append-only record of every event the manager was offered, in the order it offered them.
 *
 * <h2>Why the manager writes this, and not a gateway</h2>
 *
 * <p>The obvious design is a subscriber gateway on the same topics, and it is wrong. A gateway sees
 * <em>dispatch</em> order, and this manager's application order is not dispatch order: a fill held
 * for want of an instrument is applied when the instrument arrives, which can be arbitrarily
 * later. Recording dispatch order and replaying it would reconstruct a different computation from
 * sound records at sound offsets, which is the failure an offset cannot protect against because an
 * offset preserves an order rather than establishing one. So the append is a step of the manager's
 * own transition.
 *
 * <h2>Write-ahead: journalled before decided</h2>
 *
 * <p>An event is appended when it is <em>offered</em>, before the manager decides whether it books,
 * is held, or is a conflict. That is deliberate and it is what makes replay simple: replay re-offers
 * each record in order and the manager reaches the same decision again, because the decision is a
 * function of the state and the record. Journalling only what was applied would lose the held
 * events, and journalling after applying would lose any event a crash caught in between.
 *
 * <p>An event is appended once, on first offer. A quarantine release re-offers an event already in
 * the journal and appends nothing, because its position is already fixed; replay reaches it again
 * at that position.
 *
 * <h2>Identity and generation</h2>
 *
 * <p>The first line is a header carrying a generated journal id. A checkpoint records both the id
 * and the position, so an offset can never be read against a different or recycled journal, which
 * would otherwise replay unrelated events into a restored manager with no error at all.
 *
 * <h2>Durability is a position, not a flush</h2>
 *
 * <p>{@link #append} buffers; {@link #sync} forces to disk and advances {@link #durablePosition}.
 * The contract the checkpoint relies on is that no checkpoint may reference a position beyond the
 * durable one, which {@code PositionManager.checkpoint()} arranges by syncing first. Batched
 * syncing is the point: the cost is paid per boundary rather than per record, and
 * {@code BufferedWriter.flush()} alone would not do, because handing bytes to the operating system
 * survives the process dying and not the host failing.
 *
 * <h2>Partial tails are repaired on open, not merely tolerated on read</h2>
 *
 * <p>A crash can leave the last record truncated. Opening the journal <b>truncates the file back to
 * the last complete record</b> before any append is allowed. Tolerating it on read was not enough:
 * the torn bytes stayed in place, the next append ran on after them, and what had been a partial
 * tail became corruption in the middle of the journal. Measured as a successful first recovery
 * followed by a failed second one.
 *
 * <p>Completeness is decided by the record separator, not by whether the content parses. A record
 * that ends with a newline was fully written, so if it then fails to decode that is corruption and
 * the journal refuses to open; a record with no trailing newline was interrupted mid-write, and is
 * an event nobody was told had been accepted, so dropping it is correct. Conflating the two would
 * either discard real records or refuse to start over a write that never completed.
 *
 * <h2>Read-only, for replaying another run's journal</h2>
 *
 * <p>{@link #openReadOnly} opens a journal for replay without repairing or extending it. A resumed
 * run replays its predecessor's journal, and that journal belongs to the predecessor's run folder,
 * which must stay exactly as that run left it. An interrupted final record is therefore skipped
 * rather than cut away, and appending or syncing is refused.
 *
 * <p>Not thread-safe: owned by one manager on one dispatch thread.
 */
public final class EventJournal implements AutoCloseable {

    private static final String HEADER_PREFIX = "#journal ";

    private final Path path;
    private final String journalId;
    private final DatumCodec codec = DatumCodec.instance();

    private final boolean readOnly;
    private FileChannel channel;     // null when read-only: nothing is ever written
    private long position;           // bytes written, the offset a checkpoint references
    private long durablePosition;    // bytes known to be on disk

    /**
     * Open or create a journal at this path.
     *
     * <p>Append-only: an existing journal is continued, never truncated. Its id is read from the
     * header, so a restart keeps the identity a checkpoint may already reference.
     */
    public EventJournal(Path path) {
        this.path = Objects.requireNonNull(path, "path");
        this.readOnly = false;
        try {
            boolean fresh = !Files.exists(path) || Files.size(path) == 0;
            this.channel = FileChannel.open(path, StandardOpenOption.CREATE,
                                            StandardOpenOption.WRITE, StandardOpenOption.READ);
            if (fresh) {
                this.journalId = UUID.randomUUID().toString();
                writeLine(HEADER_PREFIX + journalId);
                sync();
            } else {
                this.journalId = readHeaderId(path);
                long repaired = truncateToLastCompleteRecord();
                this.position = repaired;
                this.durablePosition = repaired;
                channel.position(repaired);          // append, never overwrite
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open journal " + path, e);
        }
    }

    private EventJournal(Path path, boolean readOnly) {
        this.path = Objects.requireNonNull(path, "path");
        this.readOnly = readOnly;
        try {
            this.journalId = readHeaderId(path);
            this.position = completeLength(Files.readAllBytes(path));
            this.durablePosition = position;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open journal " + path, e);
        }
    }

    /**
     * Open an existing journal for replay only.
     *
     * <p>Nothing is written: an interrupted final record is ignored rather than truncated, and
     * {@link #append} and {@link #sync} refuse. For replaying a journal that belongs to another
     * run's folder, which must stay as that run left it.
     */
    public static EventJournal openReadOnly(Path path) {
        return new EventJournal(path, true);
    }

    /** Whether this journal was opened for replay only. */
    public boolean isReadOnly() {
        return readOnly;
    }

    /** The file this journal is. */
    public Path path() {
        return path;
    }

    /** This journal's generated identity, which a checkpoint records alongside its position. */
    public String journalId() {
        return journalId;
    }

    /**
     * Append one offered event.
     *
     * @return the position <em>after</em> this record: what a checkpoint taken now would reference
     */
    public long append(Datum event) {
        Objects.requireNonNull(event, "event");
        refuseIfReadOnly("append to");
        writeLine(codec.toTaggedJson(event));
        return position;
    }

    /**
     * Force everything appended so far to disk, advancing {@link #durablePosition}.
     *
     * <p>This is the barrier a publisher must cross before announcing a booking. {@link #append}
     * deliberately does not force, so without it a host failure could lose an event that
     * subscribers had already been told about: syncing before a checkpoint protects the
     * checkpoint, and says nothing about announcements made in between.
     */
    public void sync() {
        if (readOnly) {
            return;                  // nothing was written, so everything read is all there is
        }
        try {
            channel.force(true);
            durablePosition = position;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot sync journal " + path, e);
        }
    }

    /** Bytes written, durable or not. */
    public long position() {
        return position;
    }

    /** Bytes known to be on disk. No checkpoint may reference a position beyond this. */
    public long durablePosition() {
        return durablePosition;
    }

    /**
     * Every event recorded at or after {@code fromPosition}, in journalled order.
     *
     * @param expectedJournalId the id the caller's checkpoint recorded
     * @throws IllegalStateException if the id does not match, because an offset read against
     *         another journal would replay unrelated events with no error
     */
    public List<Datum> readFrom(long fromPosition, String expectedJournalId) {
        if (!journalId.equals(Objects.requireNonNull(expectedJournalId, "expectedJournalId"))) {
            throw new IllegalStateException(
                    "journal identity mismatch: this journal is '" + journalId + "' but the "
                    + "checkpoint was taken against '" + expectedJournalId + "'. Replaying an "
                    + "offset against a different journal would apply unrelated events silently.");
        }
        return readFrom(fromPosition);
    }

    /** As {@link #readFrom(long, String)}, without the identity check. For inspection. */
    public List<Datum> readFrom(long fromPosition) {
        sync();      // so a reader sees everything appended, not just what happened to be flushed
        List<String> lines;
        try {
            // Only complete records: up to the last separator. Opened for writing, the tail was
            // already repaired, so this changes nothing; read-only, it skips an interrupted final
            // record instead of reading it as corruption.
            byte[] all = Files.readAllBytes(path);
            String text = new String(all, 0, (int) completeLength(all), StandardCharsets.UTF_8);
            lines = text.isEmpty() ? List.of() : List.of(text.split("\n", -1));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read journal " + path, e);
        }

        List<Datum> events = new ArrayList<>();
        long offset = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            long lineBytes = line.getBytes(StandardCharsets.UTF_8).length + 1;   // + newline
            long lineStart = offset;
            offset += lineBytes;

            if (lineStart == 0 || line.isBlank()) {
                continue;                                  // the header, or a blank tail
            }
            if (lineStart < fromPosition) {
                continue;                                  // already folded into the checkpoint
            }
            try {
                events.add(codec.fromTaggedJson(com.inventzia.pulse.finance.reference.InstrumentMigration.upgradeTagged(line)));
            } catch (RuntimeException malformed) {
                // An interrupted final record was already cut away when the journal was opened,
                // so anything that fails here is a complete record that will not decode.
                throw new IllegalStateException(
                        "journal " + path + " is corrupt at byte " + lineStart
                        + ": a complete record that will not decode", malformed);
            }
        }
        return events;
    }

    /**
     * Cut the file back to the end of its last complete record, and verify what remains decodes.
     *
     * @return the repaired length, which is where appending resumes
     * @throws IllegalStateException if a complete record fails to decode, which is corruption
     *         rather than an interrupted write
     */
    private long truncateToLastCompleteRecord() throws IOException {
        byte[] all = Files.readAllBytes(path);
        int end = all.length;
        while (end > 0 && all[end - 1] != '\n') {
            end--;                                   // back over an interrupted final record
        }
        if (end != all.length) {
            channel.truncate(end);
            channel.force(true);
        }

        // Everything that remains ended with a separator, so every record was fully written. Any
        // that will not decode is corruption, and starting on top of it would compound it.
        String text = new String(all, 0, end, StandardCharsets.UTF_8);
        String[] lines = text.isEmpty() ? new String[0] : text.split("\n", -1);
        for (int i = 1; i < lines.length; i++) {      // 0 is the header
            if (lines[i].isBlank()) continue;
            try {
                codec.fromTaggedJson(com.inventzia.pulse.finance.reference.InstrumentMigration.upgradeTagged(lines[i]));
            } catch (RuntimeException corrupt) {
                throw new IllegalStateException(
                        "journal " + path + " holds a complete but undecodable record at line "
                        + (i + 1) + ". A record that ends with a separator was fully written, so "
                        + "this is corruption rather than an interrupted write, and appending on "
                        + "top of it would compound it.", corrupt);
            }
        }
        return end;
    }

    @Override
    public void close() {
        if (readOnly) {
            return;
        }
        try {
            sync();
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot close journal " + path, e);
        }
    }

    // ------------------------------------------------------------------

    /** The length of the file up to and including its last record separator. */
    private static long completeLength(byte[] all) {
        int end = all.length;
        while (end > 0 && all[end - 1] != '\n') {
            end--;
        }
        return end;
    }

    private void refuseIfReadOnly(String what) {
        if (readOnly) {
            throw new IllegalStateException("journal " + path + " was opened read-only, for "
                    + "replay; cannot " + what + " it. It belongs to another run's folder.");
        }
    }

    private void writeLine(String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            channel.write(java.nio.ByteBuffer.wrap(bytes));
            position += bytes.length;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot append to journal " + path, e);
        }
    }

    private static String readHeaderId(Path path) throws IOException {
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).startsWith(HEADER_PREFIX)) {
            throw new IllegalStateException(
                    "journal " + path + " has no header line, so it has no identity and no "
                    + "checkpoint can be safely replayed against it");
        }
        return lines.get(0).substring(HEADER_PREFIX.length()).trim();
    }
}
