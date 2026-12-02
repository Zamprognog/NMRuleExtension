package nmRuleExtension.materialization;

import nmRuleExtension.graphTools.SemanticGraphManager;
import nmRuleExtension.groundingEngine.GroundingEngine;
import nmRuleExtension.groundingEngine.RuleRegistry;
import nmRuleExtension.groundingEngine.SemanticGroundingEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Regression tests for the pooled in-rule check in materialization.
 *
 * <p>The materializer grounds every rule from every entity both forward and backward. A
 * per-query check sees one direction only, so an in-rule conflict blocked in one direction used
 * to come back through the other. Each conflict case is paired with a control that a
 * non-conflicting prediction still survives, and with the standard engine, which must not filter.
 */
public class MaterializerTest {

    @TempDir
    Path tempDir;

    private int fileCounter = 0;

    // ---------------------------------------------------------------- helpers

    /** Graph, known-fact set and (optionally) one constrained relation, built from {@code s\tp\to} lines. */
    private record Setup(SemanticGraphManager gm, Set<String> knownFacts) {}

    private Setup graphOf(String... triples) throws IOException {
        Path file = tempDir.resolve("graph" + (fileCounter++) + ".tsv");
        Files.writeString(file, String.join("\n", triples) + "\n");

        SemanticGraphManager gm = new SemanticGraphManager();
        gm.parseTriples(file.toString(), "\t");
        gm.finalizeGraph();
        return new Setup(gm, new HashSet<>(Arrays.asList(triples)));
    }

    private SemanticGraphManager.IntPropertyConstraint constrain(SemanticGraphManager gm, String relation) {
        SemanticGraphManager.IntPropertyConstraint constraint = new SemanticGraphManager.IntPropertyConstraint();
        gm.getPropertyIdConstraints().put(gm.getRelationDict().lookup(relation), constraint);
        return constraint;
    }

    /** Materializes with all rules and returns the new facts as {@code s\tp\to} strings. */
    private Set<String> materialize(GroundingEngine engine, Set<String> knownFacts, String... ruleLines) throws IOException {
        RuleRegistry registry = new RuleRegistry();
        for (String line : ruleLines) registry.loadRuleFromString(line);

        Path out = tempDir.resolve("out" + (fileCounter++) + ".nt");
        new Materializer(engine, registry, knownFacts).materializeByRuleConfidence(100.0, out.toString());

        return Files.readAllLines(out).stream()
                .filter(l -> !l.isBlank())
                .map(l -> l.replaceAll("^<|> \\.$", "").replace("> <", "\t"))
                .collect(Collectors.toSet());
    }

    // --------------------------------------------------- functional heads

    /** The paper's running example: each parent's birthplace is a valid grounding, but together they conflict. */
    private static final String PARENT_RULE = "10\t5\t0.5\tbornIn(X,Y) <= childOf(X,A), bornIn(A,Y)";

    private Setup woolf() throws IOException {
        return graphOf(
                "virginia\tchildOf\tleslie",
                "virginia\tchildOf\tjulia",
                "leslie\tbornIn\tlondon",
                "julia\tbornIn\tcalcutta");
    }

    /** Before pooling, the backward queries from london and from calcutta each re-added virginia. */
    @Test
    public void functionalConflictNotReaddedByBackwardQueries() throws IOException {
        Setup s = woolf();
        constrain(s.gm(), "bornIn").isFunctional = true;

        Set<String> facts = materialize(new SemanticGroundingEngine(s.gm()), s.knownFacts(), PARENT_RULE);

        assertEquals(Set.of(), facts, "two birthplaces from one rule is an in-rule violation in any direction");
    }

    /** Control: with one parent there is one value, which must survive. */
    @Test
    public void singleFunctionalValueSurvives() throws IOException {
        Setup s = graphOf(
                "virginia\tchildOf\tleslie",
                "leslie\tbornIn\tlondon");
        constrain(s.gm(), "bornIn").isFunctional = true;

        Set<String> facts = materialize(new SemanticGroundingEngine(s.gm()), s.knownFacts(), PARENT_RULE);

        assertEquals(Set.of("virginia\tbornIn\tlondon"), facts);
    }

    /** Control: dropping is per subject, so an unrelated subject of the same rule keeps its value. */
    @Test
    public void conflictDropsOnlyTheConflictingSubject() throws IOException {
        Setup s = graphOf(
                "virginia\tchildOf\tleslie",
                "virginia\tchildOf\tjulia",
                "leslie\tbornIn\tlondon",
                "julia\tbornIn\tcalcutta",
                "vanessa2\tchildOf\tthoby",
                "thoby\tbornIn\tlondon");
        constrain(s.gm(), "bornIn").isFunctional = true;

        Set<String> facts = materialize(new SemanticGroundingEngine(s.gm()), s.knownFacts(), PARENT_RULE);

        assertEquals(Set.of("vanessa2\tbornIn\tlondon"), facts);
    }

    /** The baseline must stay unfiltered. */
    @Test
    public void standardEngineKeepsBothValues() throws IOException {
        Setup s = woolf();
        constrain(s.gm(), "bornIn").isFunctional = true;

        Set<String> facts = materialize(new GroundingEngine(s.gm()), s.knownFacts(), PARENT_RULE);

        assertEquals(Set.of("virginia\tbornIn\tlondon", "virginia\tbornIn\tcalcutta"), facts);
    }

    // ------------------------------------------- inverse-functional heads

    /**
     * Flip-style rule: a place is the birthplace of whoever was born in a hospital it contains.
     * The body avoids the head relation, so the person has no birthplace in the graph and the
     * in-graph check stays out of the way.
     */
    private static final String FLIP_RULE = "10\t5\t0.5\tbirthPlaceOf(X,Y) <= contains(X,H), bornAt(Y,H)";

    /**
     * Two places contain the same hospital, so the rule gives one person two birthplaces. Before
     * pooling, the forward queries from each place saw one subject only and both facts were written.
     */
    @Test
    public void inverseFunctionalConflictNotAddedByForwardQueries() throws IOException {
        Setup s = graphOf(
                "placeA\tcontains\thospital",
                "placeB\tcontains\thospital",
                "person\tbornAt\thospital",
                "elsewhere\tbirthPlaceOf\tsomeoneElse"); // puts the head relation in the dictionary
        constrain(s.gm(), "birthPlaceOf").isInverseFunctional = true;

        Set<String> facts = materialize(new SemanticGroundingEngine(s.gm()), s.knownFacts(), FLIP_RULE);

        assertEquals(Set.of(), facts, "one person cannot get two birthplaces from one rule");
    }

    /** Control: one place containing the hospital is not a conflict. */
    @Test
    public void singleInverseFunctionalSubjectSurvives() throws IOException {
        Setup s = graphOf(
                "placeA\tcontains\thospital",
                "person\tbornAt\thospital",
                "elsewhere\tbirthPlaceOf\tsomeoneElse");
        constrain(s.gm(), "birthPlaceOf").isInverseFunctional = true;

        Set<String> facts = materialize(new SemanticGroundingEngine(s.gm()), s.knownFacts(), FLIP_RULE);

        assertEquals(Set.of("placeA\tbirthPlaceOf\tperson"), facts);
    }
}
