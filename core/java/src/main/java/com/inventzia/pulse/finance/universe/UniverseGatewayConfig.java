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

import com.inventzia.pulse.beacon.core.config.RunConfig;

import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * The universe gateway's section of the run configuration: where the universe files are.
 *
 * <pre>
 * components:
 *   universe:
 *     kind: UniverseGateway
 *     directory: universe/
 *     instruments: instruments.csv
 *     identifiers: identifiers.csv
 *     universes: universes.csv
 *     restrictions: restrictions.csv
 *     brokerMappings: broker_mappings.csv
 * </pre>
 *
 * <p>Only the instrument master is required; leave a file out and its records are simply not
 * published. A relative directory resolves against the configuration file's own directory, so a
 * run configuration and its universe can move together.
 *
 * @param directory      where the files are
 * @param instruments    the instrument master (schema A)
 * @param identifiers    alternate identifiers (schema B), or null
 * @param universes      universe snapshots (schema C), or null
 * @param restrictions   trading restrictions (schema D), or null
 * @param brokerMappings broker mappings (schema E), or null
 */
public record UniverseGatewayConfig(String directory, String instruments, String identifiers,
                                    String universes, String restrictions, String brokerMappings) {

    /** The {@code kind} this section declares. */
    public static final String KIND = "UniverseGateway";

    public UniverseGatewayConfig {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(instruments, "instruments: the instrument master is required");
    }

    /** The conventional file names in the current directory. */
    public static UniverseGatewayConfig defaults() {
        return new UniverseGatewayConfig(".", "instruments.csv", null, null, null, null);
    }

    /** The five conventional file names in {@code directory}. */
    public static UniverseGatewayConfig conventional(String directory) {
        return new UniverseGatewayConfig(directory, "instruments.csv", "identifiers.csv",
                                         "universes.csv", "restrictions.csv", "broker_mappings.csv");
    }

    /** This component's section of a run configuration. */
    public static UniverseGatewayConfig from(RunConfig config, String name) {
        return config.component(name, KIND, defaults());
    }

    /** The directory, resolved against {@code base} when relative. */
    public Path directoryFrom(Path base) {
        Path d = Path.of(directory);
        return d.isAbsolute() || base == null ? d : base.resolve(d);
    }

    /** A file's path, or empty when the configuration leaves it out. */
    public Optional<Path> file(String name, Path base) {
        return name == null ? Optional.empty() : Optional.of(directoryFrom(base).resolve(name));
    }
}
