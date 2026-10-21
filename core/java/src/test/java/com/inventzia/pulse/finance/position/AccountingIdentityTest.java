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
package com.inventzia.pulse.finance.position;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The canonical encoding of the accounting identity triple (D4a).
 *
 * <p>The property that matters is collision-freedom. An event's routing key and a checkpoint's
 * entry key are both this one string, and Beacon routes one-to-one per {@code (topic, key)}, so
 * two identities encoding alike would share one tracker and one routing slot: two strategies'
 * positions silently merged, with the books internally consistent and simply wrong.
 */
class AccountingIdentityTest {

    @Test
    void theKeyIsTheThreeComponentsInOrder() {
        assertThat(new AccountingIdentity("alpha", "book1", "CL").key())
                .isEqualTo("alpha|book1|CL");
    }

    @Test
    void parsingInvertsTheEncodingExactly() {
        AccountingIdentity id = new AccountingIdentity("alpha", "book1", "CL");
        assertThat(AccountingIdentity.parse(id.key())).isEqualTo(id);
    }

    @Test
    void aSeparatorInsideAComponentIsRefused() {
        // Without this rule ("a|b", "c", "X") and ("a", "b|c", "X") both encode to "a|b|c|X".
        assertThatThrownBy(() -> new AccountingIdentity("a|b", "c", "X"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strategyId")
                .hasMessageContaining("encode");

        assertThatThrownBy(() -> new AccountingIdentity("a", "b|c", "X"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("portfolioId");

        assertThatThrownBy(() -> new AccountingIdentity("a", "b", "C|D"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("instrumentId");
    }

    @Test
    void theTwoIdentitiesThatWouldHaveCollidedAreBothUnrepresentable() {
        // Stated as the property rather than as two separate rejections: the collision cannot be
        // constructed from either side, so no pair of distinct identities shares a key.
        assertThatThrownBy(() -> new AccountingIdentity("a|b", "c", "X"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AccountingIdentity("a", "b|c", "X"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new AccountingIdentity("a", "b", "X").key()).isEqualTo("a|b|X");
    }

    @Test
    void aBlankComponentIsRefused() {
        // A blank strategy would make the key parseable but the identity meaningless, and an
        // empty component is what an adapter produces when an attribution field was never set.
        assertThatThrownBy(() -> new AccountingIdentity("", "b", "C"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> new AccountingIdentity("a", "   ", "C"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aKeyWithTheWrongNumberOfComponentsIsRefused() {
        assertThatThrownBy(() -> AccountingIdentity.parse("alpha|book1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exactly three");
        assertThatThrownBy(() -> AccountingIdentity.parse("alpha|book1|CL|extra"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTrailingEmptyComponentIsNotSilentlyDropped() {
        // String.split discards trailing empty strings unless the limit is negative, so without
        // the -1 limit this key would parse as two components and then be rejected for the wrong
        // reason, or worse, parse as something it is not.
        assertThatThrownBy(() -> AccountingIdentity.parse("alpha|book1|"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank");
    }
}
