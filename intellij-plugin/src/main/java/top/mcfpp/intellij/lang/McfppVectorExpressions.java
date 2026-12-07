package top.mcfpp.intellij.lang;

import com.intellij.psi.PsiElement;
import top.mcfpp.language.VectorTypes;

import java.util.function.Function;
import java.util.regex.Pattern;

final class McfppVectorExpressions {
    private static final Pattern CAST = Pattern.compile("(?s).+\\bas\\s+((?:i|f)?vec[0-9]+)\\s*$");
    private McfppVectorExpressions() {}

    static McfppCallableInfo callable(PsiElement usage) {
        String name = usage.getText();
        var constructor = VectorTypes.parse(name);
        if (constructor == null && !"length".equals(name)) return null;
        var file = usage.getContainingFile();
        if (!VectorTypes.nativeOperations(McfppNamespaceResolver.infer(file).targetVersion())) return null;
        if (constructor != null) return McfppCallableInfo.fromSignature(constructor.signature(name));
        var source = file.getViewProvider().getContents();
        int dot = usage.getTextOffset() - 1;
        while (dot >= 0 && Character.isWhitespace(source.charAt(dot))) dot--;
        String receiver = McfppTypes.memberReceiver(file, dot);
        if (receiver == null) return null;
        String type = McfppTemplateLiterals.expressionType(file, receiver, usage.getTextOffset());
        return VectorTypes.parse(type) == null ? null : McfppCallableInfo.fromSignature("length(): float");
    }

    static String result(String call, String owner) {
        if (owner == null) return VectorTypes.constructorResult(call);
        if (VectorTypes.parse(owner) != null && call.startsWith("length")) {
            int open = call.indexOf('(');
            if (open > 0 && call.substring(0, open).stripTrailing().equals("length") &&
                    call.endsWith(")") && call.substring(open + 1, call.length() - 1).isBlank()) return "float";
        }
        return null;
    }

    static String arithmetic(String expression, Function<String, String> infer) {
        var cast = CAST.matcher(expression);
        if (cast.matches()) {
            var vector = VectorTypes.parse(cast.group(1));
            if (vector != null) return vector.typeName();
        }
        if (expression.startsWith("(") && top.mcfpp.language.MemberExpressions.endsAtCall(expression, 0)) {
            var vector = VectorTypes.parse(infer.apply(expression.substring(1, expression.length() - 1)));
            return vector == null ? null : vector.typeName();
        }
        if (expression.chars().noneMatch(c -> "+-*/".indexOf(c) >= 0)) return null;
        var tokens = McfppTokenScanner.lex(expression).tokens();
        int depth = 0;
        int additive = -1, multiplicative = -1;
        for (int index = 0; index < tokens.size(); index++) {
            var token = tokens.get(index);
            switch (token.text()) {
                case "(", "[", "{", "<" -> depth++;
                case ")", "]", "}", ">" -> depth--;
                case "+", "-" -> {
                    if (depth == 0 && index > 0 && tokens.get(index - 1).type() != McfppTokenTypes.OPERATOR)
                        additive = index;
                }
                case "*", "/" -> { if (depth == 0) multiplicative = index; }
                default -> { }
            }
        }
        int split = additive >= 0 ? additive : multiplicative;
        if (split > 0 && split < tokens.size() - 1) {
            var operator = tokens.get(split);
            return VectorTypes.binary(operator.text(),
                    McfppLiteralTypes.scalarBase(infer.apply(expression.substring(0, operator.start()))),
                    McfppLiteralTypes.scalarBase(infer.apply(expression.substring(operator.end()))));
        }
        if (expression.startsWith("-")) {
            var vector = VectorTypes.parse(infer.apply(expression.substring(1)));
            if (vector != null) return vector.typeName();
        }
        return null;
    }
}
