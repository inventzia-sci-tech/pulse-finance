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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.inventzia.pulse.data.datum.Datum;
import com.inventzia.pulse.data.datum.DatumCodec;
import com.inventzia.pulse.finance.position.PositionSnapshot;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Everything a manager needs to resume, as one file.
 *
 * <p>A plain JSON file, one per manager, written temp-then-rename. Not SQL and not a datum (D4c): a
 * checkpoint is read by exactly one process, its own, at startup, and is never queried or
 * subscribed to. JSON also stores the collections a datum could not, since {@code StorageMapping}
 * refuses them.
 *
 * <h2>Atomic replacement is not coherent capture, and both are needed</h2>
 *
 * <p>Temp-then-rename makes the <em>replacement</em> atomic: a reader sees the old file or the new
 * one, never a torn one. That is a guarantee about what a reader can observe and says nothing about
 * whether the saved state agrees with the saved journal position. Coherence is
 * {@code PositionManager.checkpoint()}'s job: it syncs the journal first, then captures state and
 * position as one observation, so the referenced prefix is durable before the checkpoint naming it
 * exists. Both properties are required and neither implies the other.
 *
 * <h2>What it carries, and why each is here</h2>
 *
 * <ul>
 *   <li><b>accounting</b>: one {@link PositionSnapshot} per identity, which carries the kernel's
 *       applied-event ids, so a replayed event is recognised rather than counted twice.</li>
 *   <li><b>the ledger</b>: every received event's state and payload. Without it a restart cannot
 *       say which bookings were announced, so nothing knows which subscribers are behind; and
 *       conflict detection would have no prior payload to compare against.</li>
 *   <li><b>incidents</b>: conflicting and unidentifiable events, which are evidence of receipt and
 *       would otherwise be lost silently.</li>
 *   <li><b>instruments</b>: the descriptions themselves, not the projected specs. Provenance
 *       matters, because a tracker keeps the spec it was created with and a restored manager must
 *       be able to tell a legitimate later description from one that would silently re-price
 *       history.</li>
 *   <li><b>marks</b>: so a restored manager does not report every position as unvalued until the
 *       next quote. Note the discipline this needs from a reader: a restored mark is as old as its
 *       {@code markTime} says, and must not be republished as though it were live.</li>
 *   <li><b>pending publications</b>: position points booked but never announced, retained as the
 *       original immutable updates so republication is the point that happened rather than a
 *       snapshot of state today.</li>
 *   <li><b>journal id and position</b>: the replay boundary. The id is here because an offset read
 *       against a different or recycled journal would replay unrelated events with no error.</li>
 * </ul>
 *
 * <p>Datum payloads are stored as tagged JSON strings, so every one round-trips through the same
 * {@link DatumCodec} the wire uses rather than through a second serialisation this file would have
 * to keep in step.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ManagerCheckpoint(
        int version,
        String journalId,
        long journalPosition,
        Map<String, PositionSnapshot> accounting,
        List<LedgerRecord> ledger,
        List<IncidentRecord> incidents,
        List<String> instruments,
        Map<String, Mark> marks,
        Map<String, Long> valuationFloors,
        List<UnannouncedUpdate> unannounced,
        List<PendingPublication> pending) {

    /** What this code writes. A file from a future version is refused rather than misread. */
    public static final int CURRENT_VERSION = 3;

    /**
     * The oldest version this code can read.
     *
     * <p>Version 1 predates the income and withholding terms, and is readable because the true
     * value of both in such a file is zero: terms that did not exist could not have been non-zero.
     * {@link PositionSnapshot} defaults them for exactly this reason, which is the one leniency in
     * that record. A file from a version this code does not know is refused, because a field it
     * cannot see is state that would be silently dropped.
     *
     * <h2>What version 1 carries, and the one break that is declared rather than migrated</h2>
     *
     * <p>Readability of the file is not the same as replayability of everything inside it. A
     * checkpoint embeds the payload of every event it retains, so a version-1 file can contain
     * corporate-action payloads written before the income, withholding and currency fields
     * existed. Those divide in two:
     *
     * <ul>
     *   <li><b>Share-only actions migrate.</b> A split carries no cash, so absent amounts are
     *       genuinely zero and absent currencies denote nothing missing. Such a payload replays
     *       and books identically, which {@code anOldFormatCorpActionPayloadReplaysInsteadOfReading
     *       AsCorruption} holds.</li>
     *   <li><b>Cash-bearing actions do not, and the break is declared.</b> Such a payload states a
     *       net movement and nothing else. Splitting a net into a gross and a withholding is a
     *       guess; the two terms are booked to different places in the reconciliation identity, so
     *       a guess would misstate performance while leaving the identity whole, the one error
     *       class the identity exists to catch. Migration is therefore impossible rather than
     *       unimplemented. The payload is quarantined under a receipt that names it as a declared
     *       break and asks for republication in the current format.</li>
     * </ul>
     *
     * <p>Accepted rather than engineered around because there is no retained data to support: this
     * is pre-release, no version-1 checkpoint exists outside a test, and the honest statement is
     * that version-1 recovery works for everything those files can actually contain except a cash
     * distribution nobody has ever written. Claiming unqualified version-1 recovery would be the
     * false part.
     */
    public static final int OLDEST_READABLE_VERSION = 1;

    /** One ledger entry, with its payload as tagged JSON. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LedgerRecord(String eventId, String typeId, String sourceId, long eventTime,
                               EventState state, String detail, String payload) {}

    /** One incident, under its own receipt, with its payload as tagged JSON. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IncidentRecord(String receiptId, String claimedEventId, String typeId,
                                 String sourceId, long eventTime, String reason, String payload) {}

    /** A position point booked but never announced, as tagged JSON. */
    /**
     * One event whose publication a previous run did not complete, and which outputs it still
     * owes.
     *
     * <p>The flags, not the built point. The point itself is rebuilt from the unannounced update
     * this checkpoint already carries, so storing it here as well would be a second copy that
     * could disagree with the first. What cannot be rebuilt, and what was missing, is <b>which
     * outputs are still owed</b>: a run that stored only the compact position lost the fact that
     * a state was outstanding, so recovery delivered the position, marked the event published and
     * dropped the state obligation in silence -- and, when only the state had failed, stored
     * nothing at all, so recovery published both and sent the position a second time.
     */
    public record PendingPublication(String eventId, boolean owesPosition, boolean owesState) {}

    /**
     * A booking whose position point no subscriber has seen, with the state captured when it was
     * applied.
     *
     * <p>Distinct from {@link PendingPublication}, which is an update a publisher had already
     * built and failed to send. This is one that was never offered to a publisher at all, which is
     * what a replay produces. The snapshot is here because an intermediate state cannot be
     * reconstructed from a later one: without it a deferred announcement reports whatever the
     * tracker has since become.
     */
    public record UnannouncedUpdate(String eventId, String accountingKey, long eventTime,
                                    String positionPoint, PositionSnapshot snapshot, Mark mark) {}

    public ManagerCheckpoint {
        Objects.requireNonNull(journalId, "journalId");
        accounting = accounting == null ? Map.of() : Map.copyOf(accounting);
        ledger = ledger == null ? List.of() : List.copyOf(ledger);
        incidents = incidents == null ? List.of() : List.copyOf(incidents);
        instruments = instruments == null ? List.of() : List.copyOf(instruments);
        marks = marks == null ? Map.of() : Map.copyOf(marks);
        valuationFloors = valuationFloors == null ? Map.of() : Map.copyOf(valuationFloors);
        unannounced = unannounced == null ? List.of() : List.copyOf(unannounced);
        pending = pending == null ? List.of() : List.copyOf(pending);
    }

    /**
     * The same capture against a different journal position.
     *
     * <p>For moving a boundary without restating everything else, which is how a test reproduces
     * a crash between a journal append and a checkpoint write.
     */
    public ManagerCheckpoint withJournalPosition(long position) {
        return new ManagerCheckpoint(version, journalId, position, accounting, ledger, incidents,
                                     instruments, marks, valuationFloors, unannounced, pending);
    }

    // ------------------------------------------------------------------
    // The file
    // ------------------------------------------------------------------

    private static ObjectMapper mapper() {
        return new ObjectMapper()
                .enable(SerializationFeature.INDENT_OUTPUT)   // readable: a person triages this
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                // A version-2 pending record carries a serialised position this version has no
                // field for. Refusing the file over it would turn a readable older checkpoint
                // into an unreadable one; the version check above is what guards the cases that
                // genuinely cannot be read.
                .disable(com.fasterxml.jackson.databind.DeserializationFeature
                        .FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /**
     * Write to {@code path}, atomically.
     *
     * <p>A temporary file in the same directory, then an atomic rename. Same directory because a
     * rename across filesystems is not atomic. The temporary file is forced to disk before the
     * rename, so the rename cannot publish a name whose contents are still in a buffer.
     */
    public void writeTo(Path path) {
        Objects.requireNonNull(path, "path");
        Path dir = path.toAbsolutePath().getParent();
        try {
            Files.createDirectories(dir);
            Path temp = Files.createTempFile(dir, path.getFileName().toString(), ".tmp");
            byte[] bytes = mapper().writeValueAsBytes(this);
            Files.write(temp, bytes);
            try (var ch = java.nio.channels.FileChannel.open(temp,
                    java.nio.file.StandardOpenOption.WRITE)) {
                ch.force(true);
            }
            Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING,
                       StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write checkpoint " + path, e);
        }
    }

    /** Read from {@code path}. */
    public static ManagerCheckpoint readFrom(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            ManagerCheckpoint c = mapper().readValue(
                    Files.readString(path, StandardCharsets.UTF_8), ManagerCheckpoint.class);
            c = migratePending(c);
            if (c.version() < OLDEST_READABLE_VERSION || c.version() > CURRENT_VERSION) {
                throw new IllegalStateException(
                        "checkpoint " + path + " is version " + c.version() + ", and this code "
                        + "reads " + OLDEST_READABLE_VERSION + " to " + CURRENT_VERSION
                        + ". Refused rather than misread: a field this version does not know "
                        + "about is state that would be silently dropped.");
            }
            return c;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + path, e);
        }
    }

    /**
     * Read a version-2 file's pending publications as the obligation they actually recorded.
     *
     * <p>Version 2 stored a serialised compact position per owed event and nothing else, which is
     * precisely the bug: it could express "the position output is owed" and could not express
     * "the state output is owed". So a v2 entry means the position was outstanding and says
     * nothing about the state, and that is exactly how it is read. Nothing is invented and
     * nothing is lost, because there was nothing else in the file to lose.
     *
     * <p>A migration rather than a break, unlike the version-one corporate-action payload, and
     * for the opposite reason: there a net had to be split into two terms that could not be
     * recovered from it, while here the missing field has one possible value.
     */
    private static ManagerCheckpoint migratePending(ManagerCheckpoint c) {
        if (c.version() >= 3 || c.pending().isEmpty()) {
            return c;
        }
        List<PendingPublication> migrated = new ArrayList<>();
        for (PendingPublication p : c.pending()) {
            migrated.add(new PendingPublication(p.eventId(), true, false));
        }
        return new ManagerCheckpoint(c.version(), c.journalId(), c.journalPosition(),
                                     c.accounting(), c.ledger(), c.incidents(), c.instruments(),
                                     c.marks(), c.valuationFloors(), c.unannounced(), migrated);
    }

    // ------------------------------------------------------------------
    // Payload helpers, so callers never hand-roll datum serialisation
    // ------------------------------------------------------------------

    static String encode(Datum datum) {
        return DatumCodec.instance().toTaggedJson(datum);
    }

    static Datum decode(String taggedJson) {
        return DatumCodec.instance().fromTaggedJson(taggedJson);
    }

    static List<Datum> decodeAll(List<String> taggedJson) {
        List<Datum> out = new ArrayList<>(taggedJson.size());
        for (String s : taggedJson) out.add(decode(s));
        return out;
    }
}
