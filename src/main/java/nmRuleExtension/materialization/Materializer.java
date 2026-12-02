package nmRuleExtension.materialization;

import nmRuleExtension.groundingEngine.GroundingEngine;
import nmRuleExtension.groundingEngine.RuleRegistry;
import nmRuleExtension.rules.Rule;
import nmRuleExtension.utils.DualLogger;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.util.*;

public class Materializer {

    private final GroundingEngine engine;
    private final RuleRegistry registry;
    private final Set<String> allKnownFacts;

    public Materializer(GroundingEngine engine, RuleRegistry registry, Set<String> allKnownFacts) {
        this.engine = engine;
        this.registry = registry;
        this.allKnownFacts = allKnownFacts;
    }

    /**
     * Materializes new triples until a target percentage of the original graph size is reached.
     * @param percentage Increase percentage (e.g., 10.0 for 10%, 30.0 for 30%)
     * @param outputPath Path to save the new triples in .nt format
     */
    public void materializeByTripleCount(double percentage, String outputPath) {
        long startTime = System.currentTimeMillis();
        int targetNewCount = (int) (allKnownFacts.size() * (percentage / 100.0));
        System.out.printf("--- Mode: TARGET TRIPLE COUNT ---%n");
        System.out.printf("Original graph size: %d. Target new triples (%.1f%%): %d%n",
                allKnownFacts.size(), percentage, targetNewCount);

        Set<String> newlyMaterialized = new HashSet<>();
        List<Rule> sortedRules = registry.getAllRulesSortedByConfidence();
        int totalEntities = engine.entityCount();

        System.out.println("Starting materialization using " + sortedRules.size() + " rules...");

        MaterializationStats stats = new MaterializationStats();
        for (Rule rule : sortedRules) {
            if (newlyMaterialized.size() >= targetNewCount) break;

            int triplesBeforeRule = newlyMaterialized.size();
            RuleOutcome outcome = applyRule(rule, newlyMaterialized, targetNewCount, totalEntities);

            stats.record(outcome, newlyMaterialized.size() > triplesBeforeRule);
            DualLogger.getOriginalOut().println("Rule applied. Current new triples: " + newlyMaterialized.size());
        }

        finishMaterialization(startTime, stats, newlyMaterialized, outputPath);
    }

    /**
     * Materializes new triples using only the top N% of rules ranked by confidence.
     * @param rulePercentage Percentage of rules to use (e.g., 10.0 for top 10% of rules)
     * @param outputPath Path to save the new triples in .nt format
     */
    public void materializeByRuleConfidence(double rulePercentage, String outputPath) {
        long startTime = System.currentTimeMillis();
        List<Rule> allRules = registry.getAllRulesSortedByConfidence();
        int numRulesToUse = (int) Math.ceil(allRules.size() * (rulePercentage / 100.0));
        
        System.out.printf("--- Mode: TOP N%% RULES BY CONFIDENCE ---%n");
        System.out.printf("Total rules available: %d. Using top %.1f%% (%d rules).%n",
                allRules.size(), rulePercentage, numRulesToUse);

        Set<String> newlyMaterialized = new HashSet<>();
        int totalEntities = engine.entityCount();

        MaterializationStats stats = new MaterializationStats();
        for (int i = 0; i < numRulesToUse; i++) {
            Rule rule = allRules.get(i);
            int triplesBeforeRule = newlyMaterialized.size();

            RuleOutcome outcome = applyRule(rule, newlyMaterialized, Integer.MAX_VALUE, totalEntities);

            stats.record(outcome, newlyMaterialized.size() > triplesBeforeRule);
            DualLogger.getOriginalOut().println("Rule " + (i+1) + "/" + numRulesToUse + " applied. Total new triples: " + newlyMaterialized.size());
        }

        finishMaterialization(startTime, stats, newlyMaterialized, outputPath);
    }

    /**
     * Applies one rule from every entity in both directions, pooling its predictions before any
     * of them is committed. The pool lets the engine check in-rule conflicts across all anchors
     * and both directions at once (see {@link GroundingEngine#dropInRuleConflicts}); committing
     * per query, as before, let a conflict blocked in one direction back in through the other.
     *
     * <p>Consequence for triple-count mode: the target is now checked at commit time, so a rule
     * is always grounded in full even when the target is reached part-way through it.
     */
    private RuleOutcome applyRule(Rule rule, Set<String> newlyMaterialized, int targetNewCount, int totalEntities) {
        RuleOutcome outcome = new RuleOutcome();
        String predicate = rule.getHead().getPredicate();
        Set<String> pool = new LinkedHashSet<>(); // this rule's new facts only, in discovery order

        for (int i = 0; i < totalEntities; i++) {
            String entity = engine.idToEntity(i);
            collectPredictions(rule, entity, predicate, true, pool, outcome);  // (entity, p, ?)
            collectPredictions(rule, entity, predicate, false, pool, outcome); // (?, p, entity)
        }

        outcome.inRuleDropped = engine.dropInRuleConflicts(predicate, pool);

        for (String fact : pool) {
            if (newlyMaterialized.size() >= targetNewCount) break;
            newlyMaterialized.add(fact);
        }
        return outcome;
    }

    /** Runs one (rule, anchor, direction) query and adds each predicted fact not already in the graph to {@code pool}. */
    private void collectPredictions(Rule rule, String entity, String predicate, boolean predictObject,
                                    Set<String> pool, RuleOutcome outcome) {
        try {
            Map<String, List<Float>> predictions = new HashMap<>();
            rule.apply(engine, predictObject, entity, predicate, predictions);
            outcome.rawPredictions += predictions.size();

            for (String predicted : predictions.keySet()) {
                // Construct the fact exactly as it would appear in the DataLoader
                String fact = predictObject
                        ? entity + "\t" + predicate + "\t" + predicted
                        : predicted + "\t" + predicate + "\t" + entity;
                if (!allKnownFacts.contains(fact)) pool.add(fact);
            }
        } catch (Exception e) {
            outcome.exceptions++;
        }
    }

    private void finishMaterialization(long startTime, MaterializationStats stats, Set<String> newlyMaterialized, String outputPath) {
        long endTime = System.currentTimeMillis();
        long elapsedTime = endTime - startTime;

        System.out.println("Materialization complete. Writing to file...");
        stats.print();
        System.out.printf("Total elapsed time for materialization: %d ms (%.2f seconds)%n", elapsedTime, elapsedTime / 1000.0);

        writeToNTriples(newlyMaterialized, outputPath);
    }

    /** Per-rule result accumulated across all entities / both grounding directions. */
    private static class RuleOutcome {
        int exceptions = 0;       // number of (entity, direction) attempts that threw
        int rawPredictions = 0;   // total candidate predictions produced (incl. known/duplicate facts)
        int inRuleDropped = 0;    // new facts removed by the pooled in-rule check
    }

    /** Aggregates how rules behaved during a materialization run. */
    private static class MaterializationStats {
        int totalRulesProcessed = 0;
        int fullyMaterialized = 0;       // 0 exceptions: rule ran clean end-to-end
        int partialWithExceptions = 0;   // >=1 exception but still produced some predictions
        int skippedDueToExceptions = 0;  // >=1 exception and produced 0 predictions
        int noGroundings = 0;            // subset of fullyMaterialized: 0 exceptions, 0 predictions
        int rulesAddingNewTriples = 0;   // produced at least one NEW (non-duplicate) triple
        int rulesWithInRuleDrops = 0;    // pooled in-rule check removed at least one fact
        long inRuleDropped = 0;          // facts removed by the pooled in-rule check, all rules

        void record(RuleOutcome outcome, boolean addedNewTriple) {
            totalRulesProcessed++;
            if (addedNewTriple) rulesAddingNewTriples++;
            if (outcome.inRuleDropped > 0) rulesWithInRuleDrops++;
            inRuleDropped += outcome.inRuleDropped;

            if (outcome.exceptions == 0) {
                fullyMaterialized++;
                if (outcome.rawPredictions == 0) noGroundings++;
            } else if (outcome.rawPredictions > 0) {
                partialWithExceptions++;
            } else {
                skippedDueToExceptions++;
            }
        }

        void print() {
            System.out.println("--- Rule materialization breakdown ---");
            System.out.println("  Rules processed:                       " + totalRulesProcessed);
            System.out.println("  Fully materialized (no exceptions):    " + fullyMaterialized
                    + " (of which " + noGroundings + " produced no predictions: lack of groundings)");
            System.out.println("  Partial (some exceptions, had preds):  " + partialWithExceptions);
            System.out.println("  Skipped (exceptions, no predictions):  " + skippedDueToExceptions);
            System.out.println("  Rules that added new triples:          " + rulesAddingNewTriples);
            System.out.println("  Pooled in-rule drops (facts / rules):  " + inRuleDropped + " / " + rulesWithInRuleDrops);
        }
    }

    /**
     * Legacy method for backward compatibility, defaults to triple count materialization.
     * @deprecated Use {@link #materializeByTripleCount(double, String)} or {@link #materializeByRuleConfidence(double, String)}
     */
    @Deprecated
    public void materialize(double percentage, String outputPath) {
        materializeByTripleCount(percentage, outputPath);
    }

    private void writeToNTriples(Set<String> facts, String outputPath) {
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(outputPath))) {
            for (String fact : facts) {
                String[] parts = fact.split("\t");
                // .nt format: <subject> <predicate> <object> .
                // Wrapping in angle brackets as is standard for N-Triples URIs
                String ntLine = String.format("<%s> <%s> <%s> .%n", parts[0], parts[1], parts[2]);
                writer.write(ntLine);
            }
            System.out.println("Successfully wrote " + facts.size() + " triples to " + outputPath);
        } catch (IOException e) {
            System.err.println("Error writing to file: " + e.getMessage());
        }
    }
}