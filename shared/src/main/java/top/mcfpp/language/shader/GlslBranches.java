package top.mcfpp.language.shader;

import java.util.*;

final class GlslBranches {
    record Guard(String expression, boolean expected) {}
    record Branch(int marker, int start, int end, List<Guard> guards, Map<Integer, Integer> selections) {
        boolean contains(int offset) { return start <= offset && offset < end; }
    }

    private static final class Conditional {
        final int opening;
        final List<Guard> parentGuards;
        final Map<Integer, Integer> parentSelections;
        final List<Guard> rejected = new ArrayList<>();
        Guard condition;
        int marker;
        int start;
        boolean otherwise;

        Conditional(GlslLexer.Token token, String expression, Conditional parent) {
            opening = token.start();
            parentGuards = parent == null ? List.of() : parent.guards();
            parentSelections = parent == null ? Map.of() : parent.selections();
            setBranch(token, expression);
        }

        void setBranch(GlslLexer.Token token, String expression) {
            if (condition != null) rejected.add(new Guard(condition.expression, false));
            condition = expression.isBlank() ? null : new Guard(expression, true);
            otherwise = expression.isBlank();
            marker = token.start();
            start = token.end();
        }

        List<Guard> guards() {
            var all = new ArrayList<>(parentGuards);
            all.addAll(rejected);
            if (condition != null) all.add(condition);
            return List.copyOf(all);
        }

        Map<Integer, Integer> selections() {
            var selected = new HashMap<>(parentSelections);
            selected.put(opening, marker);
            return Map.copyOf(selected);
        }

        Branch finish(int end) { return new Branch(marker, start, end, guards(), selections()); }
    }

    private GlslBranches() {}

    static List<Branch> read(List<GlslLexer.Token> tokens, int length) {
        var branches = new ArrayList<Branch>();
        var stack = new ArrayDeque<Conditional>();
        for (var token : tokens) {
            var directive = GlslPreprocessor.directive(token);
            if (directive == null) continue;
            String name = directive.name();
            switch (name) {
                case "if", "ifdef", "ifndef" ->
                        stack.push(new Conditional(token, GlslPreprocessor.condition(directive), stack.peek()));
                case "elif", "else" -> {
                    if (stack.isEmpty() || stack.peek().otherwise) continue;
                    var scope = stack.peek();
                    branches.add(scope.finish(token.start()));
                    scope.setBranch(token, GlslPreprocessor.condition(directive));
                }
                case "endif" -> {
                    if (!stack.isEmpty()) branches.add(stack.pop().finish(token.start()));
                }
                default -> {}
            }
        }
        for (var scope : stack) branches.add(scope.finish(length + 1));
        branches.sort(Comparator.comparingInt(Branch::marker));
        return branches;
    }

    /** Find a consistent set of game defines, so repeated tests of a flag agree throughout the shader. */
    static Map<String, Boolean> variant(Branch branch, Set<String> gameDefines, Map<String, String> defaults) {
        var names = new LinkedHashSet<String>();
        for (var guard : branch.guards.reversed()) {
            for (var token : GlslLexer.lex(guard.expression)) {
                if (token.kind() == GlslLexer.Kind.WORD && gameDefines.contains(token.text())) names.add(token.text());
            }
        }
        if (names.isEmpty()) return null;
        var flags = names.stream().limit(8).toList();
        for (int mask = 0; mask < (1 << flags.size()); mask++) {
            var trial = new HashMap<>(defaults);
            var changes = new HashMap<String, Boolean>();
            for (int index = 0; index < flags.size(); index++) {
                if ((mask & (1 << index)) == 0) continue;
                String name = flags.get(index);
                boolean enable = !defaults.containsKey(name);
                changes.put(name, enable);
                if (enable) trial.put(name, "1");
                else trial.remove(name);
            }
            if (branch.guards.stream().allMatch(g -> GlslPreprocessor.evaluate(g.expression, trial) == g.expected)) return Map.copyOf(changes);
        }
        return null;
    }
}
