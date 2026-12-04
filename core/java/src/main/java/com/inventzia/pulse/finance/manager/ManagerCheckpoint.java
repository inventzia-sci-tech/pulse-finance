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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 *   <li><b>unannounced updates</b>: every booking not yet published, retained as the original
 *       immutable update so republication is the point that happened rather than a snapshot of
 *       state today. This is the complete list of what subscribers are owed: an update leaves it
 *       only when its event is marked published.</li>
 *   <li><b>resumedFrom</b>: the run folder whose state this run started from, or absent for a run
 *       that started empty. Lineage only: restore does not read it, it is there so a chain of run
 *       folders can be followed back.</li>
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
        String resumedFrom,
        Map<String, Long> replacementSlots) {

    /**
     * What this code writes. A file from a future version is refused rather than misread.
     *
     * <p>Version 4 dropped the separate list of pending publications, because with one published
     * view per booking everything owed is an unannounced update. See {@link #readFrom} for how an
     * older file's list is carried over.
     *
     * <p>Version 5 records each booked event's application order ({@code bookedSeq}) and the
     * replacements an applied void still awaits ({@code replacementSlots}), which replay with
     * exclusion needs (D7). A version-4 file reads unchanged; its history has no recorded order, so
     * a void reaching into it is held rather than replayed in a guessed order.
     */
    public static final int CURRENT_VERSION = 5;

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
                               EventState state, String detail, String payload, Long bookedSeq) {}

    /** One incident, under its own receipt, with its payload as tagged JSON. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IncidentRecord(String receiptId, String claimedEventId, String typeId,
                                 String sourceId, long eventTime, String reason, String payload) {}

    /**
     * A booking whose position point no subscriber has seen, with the state captured when it was
     * applied.
     *
     * <p>Whether its publication failed or it was never offered, as after a replay, the obligation
     * is the same. The snapshot is here because an intermediate state cannot be reconstructed from
     * a later one: without it a deferred announcement reports whatever the tracker has since
     * become.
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
        replacementSlots = replacementSlots == null ? Map.of() : Map.copyOf(replacementSlots);
    }

    /**
     * The same capture against a different journal position.
     *
     * <p>For moving a boundary without restating everything else, which is how a test reproduces
     * a crash between a journal append and a checkpoint write.
     */
    public ManagerCheckpoint withJournalPosition(long position) {
        return new ManagerCheckpoint(version, journalId, position, accounting, ledger, incidents,
                                     instruments, marks, valuationFloors, unannounced, resumedFrom,
                                     replacementSlots);
    }

    /** The same capture, recording the run folder it was resumed from. */
    public ManagerCheckpoint withResumedFrom(String runFolder) {
        return new ManagerCheckpoint(version, journalId, journalPosition, accounting, ledger,
                                     incidents, instruments, marks, valuationFloors, unannounced,
                                     runFolder, replacementSlots);
    }

    // ------------------------------------------------------------------
    // The file
    // ------------------------------------------------------------------

    private static ObjectMapper mapper() {
        ObjectMapper mapper = new ObjectMapper();
        // Read through a tree so an older layout can be migrated first, and a tree must not cost
        // exactness: by default it parses a JSON number as a double, which loses precision in
        // general and the scale always (cash -396025.50 came back as -396025.5). Exact decimals,
        // kept as written, make the tree path as lossless as binding the file directly.
        mapper.setNodeFactory(com.fasterxml.jackson.databind.node.JsonNodeFactory
                .withExactBigDecimals(true));
        return mapper
                .enable(com.fasterxml.jackson.databind.DeserializationFeature
                        .USE_BIG_DECIMAL_FOR_FLOATS)
                .enable(SerializationFeature.INDENT_OUTPUT)   // readable: a person triages this
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                // Older files carry fields this version has none for, such as the pending list
                // readFrom migrates. Refusing the file over them would turn a readable older
                // checkpoint into an unreadable one; the version check is what guards the cases
                // that genuinely cannot be read.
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

    /** Read from {@code path}, migrating an older version's layout first. */
    public static ManagerCheckpoint readFrom(Path path) {
        Objects.requireNonNull(path, "path");
        try {
            ObjectMapper mapper = mapper();
            JsonNode root = mapper.readTree(Files.readString(path, StandardCharsets.UTF_8));
            int version = root.path("version").asInt(-1);
            if (version < OLDEST_READABLE_VERSION || version > CURRENT_VERSION) {
                throw new IllegalStateException(
                        "checkpoint " + path + " is version " + version + ", and this code "
                        + "reads " + OLDEST_READABLE_VERSION + " to " + CURRENT_VERSION
                        + ". Refused rather than misread: a field this version does not know "
                        + "about is state that would be silently dropped.");
            }
            if (version < 4 && root instanceof ObjectNode object) {
                migratePending(object, version, path);
            }
            return mapper.treeToValue(root, ManagerCheckpoint.class);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read checkpoint " + path, e);
        }
    }

    /**
     * Carry an older file's pending publications into version 4, which has no list for them.
     *
     * <p>Up to version 3 there were two published views, the compact {@code Position} and the
     * {@code PositionState}, and a version-3 list said which of them each event still owed. Only the
     * state exists now, and an unannounced update means "owed to it". So a version-3 entry resolves
     * to one of two things, and neither is a guess:
     *
     * <ul>
     *   <li><b>The state was owed.</b> Nothing to do: the event's unannounced update is already in
     *       the file, and that is the obligation.</li>
     *   <li><b>Only the position was owed</b>, so the state was delivered. Under version 4 that
     *       event is fully delivered, and leaving its update in place would make a restore send the
     *       state a second time. It is completed here: its ledger record becomes
     *       {@code PUBLISHED} and its update is removed.</li>
     * </ul>
     *
     * <p><b>A version-1 or version-2 entry is refused: a declared compatibility break.</b> Those
     * versions recorded only that the compact view was owed, never whether the state reached its
     * subscribers, so the entry cannot say whether the event is delivered. Reading it as delivered
     * could silently lose a point a subscriber never received; reading it as owed could send one
     * twice. Either is a guess, so the file is refused, naming the break, rather than resolved.
     * Accepted rather than engineered around because no such file exists outside a test; a
     * version-1 or version-2 file with no pending entries is unambiguous and still reads. A
     * version-3 entry must state {@code owesState} explicitly, for the same reason.
     *
     * @throws IllegalStateException for an entry whose delivery the file cannot establish
     */
    private static void migratePending(ObjectNode root, int version, Path path) {
        JsonNode pending = root.remove("pending");
        if (pending == null || !pending.isArray() || pending.isEmpty()) {
            return;
        }
        if (version < 3) {
            throw new IllegalStateException("checkpoint " + path + " is version " + version
                    + " and records " + pending.size() + " pending publication(s). That version "
                    + "recorded only that the compact Position was owed, not whether the "
                    + "PositionState reached subscribers, so whether these events are delivered "
                    + "cannot be established. Refused rather than guessed: a declared compatibility "
                    + "break. Restore from a version-3 or later checkpoint, or replay the journal "
                    + "from empty.");
        }
        java.util.Set<String> delivered = new java.util.HashSet<>();
        for (JsonNode entry : pending) {
            JsonNode owesState = entry.get("owesState");
            if (owesState == null || !owesState.isBoolean()) {
                throw new IllegalStateException("checkpoint " + path + ": pending entry "
                        + entry + " does not state owesState, so whether its state was delivered "
                        + "cannot be established. Refused rather than guessed.");
            }
            if (!owesState.booleanValue()) {
                delivered.add(entry.path("eventId").asText());
            }
        }
        if (delivered.isEmpty()) {
            return;
        }
        if (root.get("ledger") instanceof ArrayNode ledger) {
            for (JsonNode record : ledger) {
                if (record instanceof ObjectNode r
                        && delivered.contains(r.path("eventId").asText())
                        && "BOOKED".equals(r.path("state").asText())) {
                    r.put("state", "PUBLISHED");
                }
            }
        }
        if (root.get("unannounced") instanceof ArrayNode unannounced) {
            for (java.util.Iterator<JsonNode> it = unannounced.elements(); it.hasNext(); ) {
                if (delivered.contains(it.next().path("eventId").asText())) {
                    it.remove();
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Payload helpers, so callers never hand-roll datum serialisation
    // ------------------------------------------------------------------

    static String encode(Datum datum) {
        return DatumCodec.instance().toTaggedJson(datum);
    }

    static Datum decode(String taggedJson) {
        return DatumCodec.instance().fromTaggedJson(
                com.inventzia.pulse.finance.reference.InstrumentMigration.upgradeTagged(taggedJson));
    }

    static List<Datum> decodeAll(List<String> taggedJson) {
        List<Datum> out = new ArrayList<>(taggedJson.size());
        for (String s : taggedJson) out.add(decode(s));
        return out;
    }
}
