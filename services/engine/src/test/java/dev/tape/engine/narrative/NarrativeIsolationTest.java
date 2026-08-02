package dev.tape.engine.narrative;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The architectural constraint, enforced rather than remembered.
 *
 * <p>The brief for this layer is one sentence: <em>the LLM does not detect anything; it only
 * explains alerts that deterministic detectors already produced, and it must be enforced
 * architecturally so it cannot drift.</em> A javadoc paragraph is not enforcement -- it is a note
 * to whoever reads it next, and the change that erodes this will be made by somebody who did not.
 * This test is what fails.
 *
 * <p>Three checks, corresponding to the three claims in {@code package-info.java}:
 *
 * <ol>
 *   <li>the package reaches nothing outward, so it cannot go and look at the data;
 *   <li>{@link NarrativeService} cannot hand back anything alert-shaped, so it cannot create or
 *       modify a finding;
 *   <li>nothing in the package produces a collection of alerts, so it cannot produce a filtered
 *       list either -- which is what suppression would look like.
 * </ol>
 *
 * <p>Source-text scanning rather than a bytecode analyser. It is thirty lines against a dependency,
 * per {@code AGENTS.md} §5, and it is strictly stronger for this purpose: an import check can be
 * evaded by writing a fully-qualified name inline, and a text scan cannot.
 */
class NarrativeIsolationTest {

    private static final Path SOURCES = Path.of("src/main/java/dev/tape/engine/narrative");

    /**
     * The only packages the narrative layer may reach.
     *
     * <p>{@code model}, {@code book} and {@code surveillance} are the pure value layers -- an
     * alert, its evidence, and a photograph of a book. Everything else in this repository is
     * either a way to read the message stream or a way to write an alert, and both are exactly
     * what this package must not have.
     */
    private static final List<String> ALLOWED_TAPE_PACKAGES =
            List.of("dev.tape.engine.model.", "dev.tape.engine.book.", "dev.tape.engine.surveillance.");

    /**
     * Names that must not appear anywhere in the package's source, imported or fully qualified.
     *
     * <p>Word-boundary matched, so {@code DetectorType} -- which is part of an alert and is
     * allowed -- does not trip the {@code Detector} entry.
     */
    private static final List<String> FORBIDDEN = List.of(
            // The message stream, in every form it takes.
            "MessageStore",
            "SessionMessage",
            "MarketMessage",
            "ReplaySource",
            "SessionReplay",
            "OrderBook",
            // The detectors themselves, and anywhere their output is written.
            "Detector",
            "DetectorPipeline",
            "AlertSink",
            "AlertStore",
            "SurveillanceConfig",
            // Impurity, on the same terms as dev.tape.engine.book.
            "Instant",
            "LocalDateTime",
            "Random",
            "UUID");

    // --- 1. the package reaches nothing outward ---------------------------------------

    @Test
    void importsNothingOutsideTheJdkAndThePureValueLayers() {
        List<String> violations = new ArrayList<>();
        for (Path source : sources()) {
            for (String line : lines(source)) {
                if (!line.startsWith("import ")) {
                    continue;
                }
                String imported = line.substring("import ".length()).replace("static ", "");
                if (imported.startsWith("java.")) {
                    continue;
                }
                if (imported.startsWith("dev.tape.engine.")
                        && ALLOWED_TAPE_PACKAGES.stream().anyMatch(imported::startsWith)) {
                    continue;
                }
                violations.add(source.getFileName() + ": " + line);
            }
        }
        assertThat(violations)
                .as("the narrative layer may only see an alert, its evidence and a book snapshot")
                .isEmpty();
    }

    @Test
    void mentionsNoPartOfThePipelineThatProducedTheAlert() {
        List<String> violations = new ArrayList<>();
        for (Path source : sources()) {
            String body = withoutComments(read(source));
            for (String forbidden : FORBIDDEN) {
                if (Pattern.compile("\\b" + Pattern.quote(forbidden) + "\\b")
                        .matcher(body)
                        .find()) {
                    violations.add(source.getFileName() + " references " + forbidden);
                }
            }
        }
        assertThat(violations)
                .as("a narrative that could reach the message stream could form an opinion the detector did not")
                .isEmpty();
    }

    /** Spring in here would be a framework in a pure package and a way to reach a bean holding a store. */
    @Test
    void containsNoFrameworkAnnotations() {
        for (Path source : sources()) {
            assertThat(withoutComments(read(source)))
                    .as("%s", source.getFileName())
                    .doesNotContain("org.springframework")
                    .doesNotContain("@Component")
                    .doesNotContain("@Service")
                    .doesNotContain("@Bean");
        }
    }

    // --- 2. the service cannot hand back a finding -------------------------------------

    @Test
    void narrativeServiceReturnsNothingAlertShaped() {
        List<String> violations = new ArrayList<>();
        for (Method method : NarrativeService.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            String returned = method.getGenericReturnType().getTypeName();
            if (returned.contains("dev.tape.engine.surveillance")) {
                violations.add(method.getName() + " returns " + returned);
            }
        }
        assertThat(violations)
                .as("the return type is the guardrail a prompt cannot drift past")
                .isEmpty();
    }

    /** Pinned so a rename cannot quietly make the check above vacuous. */
    @Test
    void narrativeServiceStillTakesARequestAndReturnsANarrative() throws NoSuchMethodException {
        Method describe = NarrativeService.class.getMethod("describe", NarrativeRequest.class);

        assertThat(describe.getReturnType()).isEqualTo(Narrative.class);
    }

    // --- 3. nothing in the package produces a list of alerts ---------------------------

    @Test
    void noTypeInThePackageProducesACollectionOfAlerts() throws ClassNotFoundException {
        List<String> violations = new ArrayList<>();
        for (Path source : sources()) {
            String name = source.getFileName().toString().replace(".java", "");
            if ("package-info".equals(name)) {
                continue;
            }
            Class<?> type = Class.forName("dev.tape.engine.narrative." + name);
            for (Method method : type.getDeclaredMethods()) {
                String returned = method.getGenericReturnType().getTypeName();
                if (returned.contains("dev.tape.engine.surveillance.Alert") && returned.contains("<")) {
                    violations.add(type.getSimpleName() + "." + method.getName() + " returns " + returned);
                }
            }
        }
        assertThat(violations)
                .as("returning a filtered list of alerts is what suppression would look like")
                .isEmpty();
    }

    // --- reading ----------------------------------------------------------------------

    private static List<Path> sources() {
        try (Stream<Path> found = Files.list(SOURCES)) {
            return found.filter(path -> path.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + SOURCES.toAbsolutePath(), e);
        }
    }

    private static String read(Path source) {
        try {
            return Files.readString(source, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("could not read " + source, e);
        }
    }

    private static List<String> lines(Path source) {
        return read(source).lines().map(String::strip).toList();
    }

    /**
     * Strips comments before matching.
     *
     * <p>Otherwise the javadoc explaining <em>why</em> this package must not touch
     * {@code MessageStore} would itself fail the test that enforces it -- and the fix a future
     * reader would reach for is deleting the explanation.
     */
    private static String withoutComments(String body) {
        return body.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("//[^\\n]*", "");
    }
}
