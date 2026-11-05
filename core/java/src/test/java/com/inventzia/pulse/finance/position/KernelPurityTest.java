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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The accounting kernel imports nothing but the JDK, and that is now enforced rather than asserted.
 *
 * <p>This package's purity is claimed in the README, in {@code PositionTracker}'s own javadoc, in
 * the transitioning notes and in {@code InstrumentCatalog}'s explanation of why the projection
 * lives elsewhere. Four statements of an invariant with nothing checking it, which is the shape of
 * every drift this port has had to correct: one rule, several independent restatements, and
 * eventually they disagree.
 *
 * <p>What purity buys is concrete, not aesthetic. The arithmetic is proven against shared fixtures
 * with no engine, no persistence and no clock, and the fixtures are consumed identically from
 * Python. A single import of pulse-beacon here would make the kernel untestable without starting
 * one, and the next change to want it is the actor wrapper, which is why this guard arrives now
 * rather than after.
 *
 * <p>Reading source rather than inspecting bytecode is deliberate: an unused import would pass a
 * bytecode check while still declaring a dependency a reader must reason about.
 */
class KernelPurityTest {

    /** Only the JDK, and this package itself, which needs no import. */
    private static final String ALLOWED_PREFIX = "java.";

    private static Path packageDirectory() {
        // Surefire runs with the module's basedir as the working directory.
        return Path.of(System.getProperty("user.dir"))
                .resolve("src/main/java/com/inventzia/pulse/finance/position");
    }

    @Test
    void thereAreKernelSourcesToCheck() {
        // Guards the guard: if the path were wrong, the test below would pass having read nothing.
        Path dir = packageDirectory();
        assertThat(dir).as("kernel sources must be where this test looks").isDirectory();
        assertThat(sourceFiles()).as("the kernel is not empty").hasSizeGreaterThanOrEqualTo(6);
    }

    @Test
    void theKernelImportsOnlyTheJdk() throws IOException {
        List<String> offenders = new ArrayList<>();

        for (Path file : sourceFiles()) {
            for (String line : Files.readAllLines(file)) {
                String trimmed = line.strip();
                if (!trimmed.startsWith("import ")) {
                    if (trimmed.startsWith("public ") || trimmed.startsWith("final ")) {
                        break;              // past the import block; stop reading this file
                    }
                    continue;
                }
                String imported = trimmed
                        .substring("import ".length())
                        .replaceFirst("^static ", "")
                        .replace(";", "")
                        .strip();
                if (!imported.startsWith(ALLOWED_PREFIX)) {
                    offenders.add(file.getFileName() + ": " + imported);
                }
            }
        }

        assertThat(offenders)
                .as("the accounting kernel must depend on nothing but the JDK, so the arithmetic "
                    + "stays provable against fixtures without an engine. Put code that needs "
                    + "pulse-data or pulse-beacon in another package, as InstrumentCatalog does.")
                .isEmpty();
    }

    private static List<Path> sourceFiles() {
        try (Stream<Path> files = Files.list(packageDirectory())) {
            return files.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        } catch (IOException e) {
            throw new AssertionError("cannot read the kernel package: " + packageDirectory(), e);
        }
    }
}
