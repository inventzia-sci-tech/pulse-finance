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
 * <h2>Partial tails</h2>
 *
 * <p>A crash can leave the last line truncated. {@link #readFrom} discards a trailing line that is
 * not valid JSON rather than failing the restore, because a half-written record is an event that
 * was never acknowledged: the feed's business, not the journal's. A truncated line anywhere but at
 * the end is corruption and does fail.
 *
 * <p>Not thread-safe: owned by one manager on one dispatch thread.
 */
public final class EventJournal implements AutoCloseable {

    private static final String HEADER_PREFIX = "#journal ";

    private final Path path;
    private final String journalId;
    private final DatumCodec codec = DatumCodec.instance();

    private FileChannel channel;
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
                this.position = Files.size(path);
                this.durablePosition = this.position;
                channel.position(this.position);     // append, never overwrite
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open journal " + path, e);
        }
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
        writeLine(codec.toTaggedJson(event));
        return position;
    }

    /** Force everything appended so far to disk, advancing {@link #durablePosition}. */
    public void sync() {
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
            lines = Files.readAllLines(path, StandardCharsets.UTF_8);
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
            boolean last = i == lines.size() - 1;
            try {
                events.add(codec.fromTaggedJson(line));
            } catch (RuntimeException malformed) {
                if (last) {
                    // A truncated final record is an event that was never acknowledged. Dropping
                    // it is correct; failing the restore over it would be refusing to start
                    // because of a write that, by definition, nobody was told had succeeded.
                    break;
                }
                throw new IllegalStateException(
                        "journal " + path + " is corrupt at byte " + lineStart
                        + ": a malformed record that is not the final line", malformed);
            }
        }
        return events;
    }

    @Override
    public void close() {
        try {
            sync();
            channel.close();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot close journal " + path, e);
        }
    }

    // ------------------------------------------------------------------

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
