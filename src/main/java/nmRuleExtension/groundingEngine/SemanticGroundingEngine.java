package nmRuleExtension.groundingEngine;

import nmRuleExtension.graphTools.Graph;
import nmRuleExtension.graphTools.SemanticGraphManager;

import java.util.*;
import java.util.stream.IntStream;

public class SemanticGroundingEngine extends GroundingEngine{

    private final Map<Integer, Set<Integer>> entityIdTypes;
    private final Map<Integer, SemanticGraphManager.IntPropertyConstraint> propertyIdConstraints;
    private final Map<Integer, Set<Integer>> disjointClasses;

    public SemanticGroundingEngine(SemanticGraphManager gm) {
        super(gm);
        this.entityIdTypes = gm.getEntityIdTypes();
        this.propertyIdConstraints = gm.getPropertyIdConstraints();
        this.disjointClasses = gm.getDisjointClasses();
    }

    /**
     * Intercepts the query right at the start to ensure domain, range, and
     * functional properties are respected for the specific query node.
     */
    @Override
    protected boolean isQueryValid(String queryNodeStr, String targetRelationStr, Boolean predictObject) {
        int queryNodeId = entityDict.lookup(queryNodeStr);
        int headRelationId = relationDict.lookup(targetRelationStr);

        if (headRelationId == -1 || queryNodeId == -1) {
            return true; // Probably something is probably wrong in the semantic parsing phase
        }

        SemanticGraphManager.IntPropertyConstraint propertyConstraint = propertyIdConstraints.get(headRelationId);
        if (propertyConstraint == null) {
            return true; // No constraints defined for this relation
        }
        SemanticGraphManager.IntPropertyConstraint targetRelationConstraints = propertyIdConstraints.get(headRelationId);

        Set<Integer> queryNodeTypes = entityIdTypes.getOrDefault(queryNodeId, Collections.emptySet());

        if (predictObject) {
            // Predicting (s, p, ?) -> queryNodeStr is the subject 's' (e.g., amy)

            // 1. Check DOMAIN of p

            if (hasDisjointConflict(queryNodeTypes, targetRelationConstraints.disjointWithDomain)) return false;

            // 3. Check FUNCTIONAL property of p
            if (propertyConstraint.isFunctional) {
                int[] existingTargets = graph.getForwardTargets(queryNodeId, headRelationId);
                // If it already has an outgoing edge for this functional relation, fail
                return existingTargets == null || existingTargets.length <= 0;
            }
        } else {
            // Predicting (?, p, o) -> queryNodeStr is the object 'o' (e.g., london)

            // 2. Check RANGE of p
            if (hasDisjointConflict(queryNodeTypes, targetRelationConstraints.disjointWithRange)) return false;

            // 3. Check FUNCTIONAL property of p
            if (propertyConstraint.isFunctional) {
                // If we are predicting subject (?, p, o) and p is functional,
                // we'll check each predicted subject in checkSuccess/checkStartingNodeSuccess.
                // However, if the object 'o' itself already has multiple subjects, it's not a functional issue, but inverse functional.
                // Wait, if p is functional, then ANY s can have at most one o.
                // In isQueryValid, queryNodeId is 'o'. We don't know 's' yet.
                // So we can't check if 's' already has an outgoing 'p' edge here.
            }

            // 4. Check INVERSE FUNCTIONAL property of p
            if (propertyConstraint.isInverseFunctional) {
                int[] existingSubjects = graph.getBackwardTargets(queryNodeId, headRelationId);
                // If it already has an incoming edge for this inverse functional relation, fail
                return existingSubjects == null || existingSubjects.length <= 0;
            }
        }

        return true; // All semantic checks passed, proceed with graph search
    }

    @Override
    protected boolean checkSuccess(Graph graph, int startNodeId, String headVariable, int[] bindings, String[] varNames, List<Map<String, String>> ruleGroundings, int targetRelationId, Boolean predictObject) {

        // Happens only for unary rules, via findSatisfyingStartNodes. The semantic checks for
        // that path live in checkStartingNodeSuccess, so none are applied here — but the
        // grounding must still be RECORDED, because findSatisfyingStartNodes decides whether a
        // start node satisfied the rule by testing whether the results list is non-empty.
        // Returning early without delegating leaves that list empty for every node, so no start
        // node is ever collected.
        if (headVariable == null) {
            return super.checkSuccess(graph, startNodeId, headVariable, bindings, varNames,
                    ruleGroundings, targetRelationId, predictObject);
        }

        int predictedEntityId =  this.entityDict.lookup(headVariable); //clunky but unary rules don't have a head variable usually
        if (predictedEntityId == -1) {
            int headVariableIndex = IntStream.range(0, varNames.length)
                    .filter(i -> varNames[i].equals(headVariable))
                    .findFirst()
                    .orElse(-1);

            if (headVariableIndex == -1) return true;
            predictedEntityId = bindings[headVariableIndex];
            if (predictedEntityId == -1) return true; // head variable unbound, nothing to check
        }

        // 1. Process the standard success binding
        Map<String, String> successfulBinding = new HashMap<>();
        for (int i = 0; i < bindings.length; i++) {
            if (varNames[i] != null && bindings[i] != -1) {
                successfulBinding.put(varNames[i], entityDict.getString(bindings[i]));
            }
        }
        ruleGroundings.add(successfulBinding); //todo: check if set or list

        // 2. CHECK SEMANTIC CONSTRAINTS
        SemanticGraphManager.IntPropertyConstraint targetRelationConstraints = propertyIdConstraints.get(targetRelationId);

        if (targetRelationConstraints != null) {
            // functional and inverse functional case - in rule issue (in-graph dealt by @isQueryValid)
            String predictedEntityStr = entityDict.getString(predictedEntityId);
            if (predictObject) {
                if (targetRelationConstraints.isFunctional && predictsSecondDistinctValue(ruleGroundings, headVariable, predictedEntityStr)) {
                    // Clear the results because this rule is fundamentally invalid
                    ruleGroundings.clear();
                    return false;
                }
                // Predicting (s, p, o_candidate): if o_candidate already has an incoming subject for p
                // other than the anchor s, predicting it would give p two subjects for the same object,
                // violating inverse functionality.
                if (targetRelationConstraints.isInverseFunctional) {
                    int[] existingSubjects = graph.getBackwardTargets(predictedEntityId, targetRelationId);
                    if (hasEdgeToOther(existingSubjects, startNodeId)) {
                        ruleGroundings.clear();
                        return false;
                    }
                }
            } else {
                if (targetRelationConstraints.isFunctional) {
                    int[] existingTargets = graph.getForwardTargets(predictedEntityId, targetRelationId);
                    if (hasEdgeToOther(existingTargets, startNodeId)) {
                        ruleGroundings.clear();
                        return false;
                    }
                }
                if (targetRelationConstraints.isInverseFunctional && predictsSecondDistinctValue(ruleGroundings, headVariable, predictedEntityStr)) {
                    // Clear the results because this rule is fundamentally invalid
                    ruleGroundings.clear();
                    return false;
                }
            }

            // domain and range
            Set<Integer> predictedNodeTypes = entityIdTypes.getOrDefault(predictedEntityId, Collections.emptySet());

            if (!predictedNodeTypes.isEmpty()) {
                if (predictObject) {
                    // Predicting Object -> check against Range
                    if (hasDisjointConflict(predictedNodeTypes, targetRelationConstraints.disjointWithRange)) {
                        ruleGroundings.clear();
                        return false;
                    }
                } else {
                    // Predicting Subject -> check against Domain
                    if (hasDisjointConflict(predictedNodeTypes, targetRelationConstraints.disjointWithDomain)) {
                        ruleGroundings.clear();
                        return false;
                    }
                }
            }
        }

        // Constraint passed, continue searching for more bindings
        return true;
    }

    @Override
    protected boolean checkStartingNodeSuccess(Graph graph, List<String> validStartNodes, int knownEntityId, int headRelationId, int startNodeId, Boolean predictObject) {
        SemanticGraphManager.IntPropertyConstraint targetRelationConstraints = propertyIdConstraints.get(headRelationId);

        if (targetRelationConstraints != null) {
            // functional and inverse functional case - in rule issue (in-graph dealt by @isQueryValid)
            // validStartNodes holds distinct entities, so its size is a valid distinct-value count here.
            if (predictObject) {
                if (targetRelationConstraints.isFunctional && validStartNodes.size() > 1) return false;
                // Predicting (s, p, o_candidate) via unary rule: if o_candidate already has an incoming
                // subject for p other than the anchor s, it violates inverse functionality.
                if (targetRelationConstraints.isInverseFunctional) {
                    int[] existingSubjects = graph.getBackwardTargets(startNodeId, headRelationId);
                    if (hasEdgeToOther(existingSubjects, knownEntityId)) return false;
                }
            } else {
                if (targetRelationConstraints.isFunctional) {
                    int[] existingTargets = graph.getForwardTargets(startNodeId, headRelationId);
                    if (hasEdgeToOther(existingTargets, knownEntityId)) return false;
                }
                if (targetRelationConstraints.isInverseFunctional && validStartNodes.size() > 1) return false;
            }

            // domain and range
            Set<Integer> predictedNodeTypes = entityIdTypes.getOrDefault(startNodeId, Collections.emptySet());

            if (!predictedNodeTypes.isEmpty()) {
                // Use the new disjoint conflict checker
                if (predictObject) {
                    // Predicting Object -> check against Range
                    if (hasDisjointConflict(predictedNodeTypes, targetRelationConstraints.disjointWithRange)) return false;
                } else {
                    // Predicting Subject -> check against Domain
                    if (hasDisjointConflict(predictedNodeTypes, targetRelationConstraints.disjointWithDomain)) return false;
                }
            }
        }
        return true;
    }

    /**
     * In-rule check over ALL of one rule's predictions, pooled across anchors and directions.
     *
     * <p>The per-grounding checks above only see one (rule, anchor, direction) query. The
     * materializer runs every rule from every entity both forward and backward, so a functional
     * conflict blocked by the forward query from {@code s} comes back through the backward
     * queries from each of the conflicting objects (each sees one value only). The inverse-
     * functional case leaks the same way through the forward queries.
     *
     * <p>All-or-nothing, as in the per-query check: under a functional head, every fact whose
     * subject gets two or more distinct objects from this rule is dropped; under an inverse-
     * functional head, every fact whose object gets two or more distinct subjects. Both are
     * computed on the original pool, so one removal cannot hide another conflict.
     *
     * <p>The pool holds only facts not already in the graph. That loses nothing: a new fact that
     * conflicts with a known one is an in-graph violation, already rejected per grounding.
     */
    @Override
    public int dropInRuleConflicts(String headRelation, Set<String> pool) {
        int headRelationId = relationDict.lookup(headRelation);
        if (headRelationId == -1 || pool.isEmpty()) return 0;

        SemanticGraphManager.IntPropertyConstraint constraint = propertyIdConstraints.get(headRelationId);
        if (constraint == null || !(constraint.isFunctional || constraint.isInverseFunctional)) return 0;

        Set<String> conflictingSubjects = constraint.isFunctional ? keysWithManyValues(pool, 0, 2) : Set.of();
        Set<String> conflictingObjects = constraint.isInverseFunctional ? keysWithManyValues(pool, 2, 0) : Set.of();
        if (conflictingSubjects.isEmpty() && conflictingObjects.isEmpty()) return 0;

        int before = pool.size();
        pool.removeIf(fact -> {
            String[] t = fact.split("\t");
            return conflictingSubjects.contains(t[0]) || conflictingObjects.contains(t[2]);
        });
        return before - pool.size();
    }

    /** Keys (column {@code keyIdx}) that occur with two or more distinct values (column {@code valIdx}). */
    private static Set<String> keysWithManyValues(Set<String> facts, int keyIdx, int valIdx) {
        Map<String, String> firstValue = new HashMap<>();
        Set<String> conflicting = new HashSet<>();
        for (String fact : facts) {
            String[] t = fact.split("\t");
            String seen = firstValue.putIfAbsent(t[keyIdx], t[valIdx]);
            if (seen != null && !seen.equals(t[valIdx])) conflicting.add(t[keyIdx]);
        }
        return conflicting;
    }

    /**
     * Returns TRUE if the current grounding predicts a head entity different from the one
     * predicted by earlier groundings of the same rule. Counts distinct predicted values
     * rather than raw groundings, since the same entity can be reached via multiple paths.
     * Assumes earlier groundings all agree (a second value aborts the search immediately).
     * For constant heads the variable is absent from the binding maps, so this never fires.
     */
    private boolean predictsSecondDistinctValue(List<Map<String, String>> ruleGroundings, String headVariable, String predictedEntityStr) {
        if (ruleGroundings.size() <= 1) return false;
        String firstPredicted = ruleGroundings.get(0).get(headVariable);
        return firstPredicted != null && !firstPredicted.equals(predictedEntityStr);
    }

    /**
     * Returns TRUE if the array contains an entity other than the anchor (query) entity.
     * An existing edge back to the anchor is the queried fact itself, not a violation.
     */
    private boolean hasEdgeToOther(int[] targets, int anchorId) {
        if (targets == null) return false;
        for (int target : targets) {
            if (target != anchorId) return true;
        }
        return false;
    }

    /**
     * Helper method implementing Open World disjointness logic.
     * Returns TRUE if there is a conflict (meaning it should be rejected).
     */
    private boolean hasDisjointConflict(Set<Integer> entityTypes, Set<Integer> precomputedDisjointClasses) {
        if (precomputedDisjointClasses.isEmpty() || entityTypes.isEmpty()) {
            return false;
        }

        // Collections.disjoint returns true if the two sets have NO elements in common.
        // If they are NOT disjoint, they share an element, meaning we found a conflict.
        return !Collections.disjoint(entityTypes, precomputedDisjointClasses);
    }
}
