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
package com.inventzia.pulse.finance.universe;

import com.inventzia.pulse.beacon.core.AbstractActor;
import com.inventzia.pulse.beacon.core.Topic;
import com.inventzia.pulse.data.datum.Datum;

/**
 * The base of every client that uses the universe: it receives what a universe gateway publishes,
 * keeps it in one {@link UniverseView}, and hands everything else to the subclass.
 *
 * <p>A subclass reads the universe through {@link #universe()} and handles its own data in
 * {@link #onData}. To react to a universe change, such as the position manager releasing fills
 * that waited for an instrument, it overrides {@link #onUniverseChange}, which is called after the
 * view already holds the change.
 *
 * <p>To receive the universe, register the actor with the gateway's subscriptions merged into its
 * own: {@code UniverseGateway.subscriptions()}.
 */
public abstract class UniverseActor extends AbstractActor {

    private final UniverseView universe = new UniverseView();

    protected UniverseActor(String name) {
        super(name);
    }

    /** What this client knows about the universe. */
    public final UniverseView universe() {
        return universe;
    }

    /**
     * Routes a record: a universe record to the view and then {@link #onUniverseChange}, anything
     * else to {@link #onData}. A subclass may wrap this, for instance to act before or after every
     * event, but must call it, or the view stops being kept.
     */
    @Override
    public <P extends Datum> void onEvent(Topic<P> topic, P payload) {
        if (universe.apply(payload)) {
            onUniverseChange(topic, payload);
        } else {
            onData(topic, payload);
        }
    }

    /** A universe record has been applied to the view. Does nothing unless overridden. */
    protected <P extends Datum> void onUniverseChange(Topic<P> topic, P record) {
    }

    /** Anything that is not a universe record. */
    protected abstract <P extends Datum> void onData(Topic<P> topic, P payload);
}
