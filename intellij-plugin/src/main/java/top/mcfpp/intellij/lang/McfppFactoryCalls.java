package top.mcfpp.intellij.lang;

import com.intellij.psi.PsiElement;
import org.jetbrains.annotations.Nullable;
import top.mcfpp.language.StructuralTypes;

import java.util.Set;

/** Native fallback for ordinary source factories when the language server is not running. */
final class McfppFactoryCalls {
    private static final Set<String> NUMERIC = Set.of("byte", "short", "int", "long", "float", "double");
    private static final Set<String> SCALAR = Set.of("bool", "string", "text");

    private McfppFactoryCalls() {}

    static @Nullable String argumentMismatch(PsiElement element, McfppFile file) {
        var node = element.getNode();
        if (node == null || element.getFirstChild() != null) return null;
        boolean explicit = "new".equals(element.getText());
        if (!explicit && node.getElementType() != McfppTokenTypes.IDENTIFIER) return null;
        var call = McfppCallContext.fromCallee(element);
        if (call == null) return null;
        if (!explicit && McfppSymbolResolver.resolve(element).stream().noneMatch(target -> {
            var model = McfppFileModels.get(target.getContainingFile());
            var type = model.declarationAt(target.getTextOffset());
            return type != null && type.kind() == McfppSymbolKind.TYPE && model.symbols().stream().anyMatch(symbol ->
                    symbol.kind() == McfppSymbolKind.CONSTRUCTOR && "new".equals(symbol.name()) && type.name().equals(symbol.owner()));
        })) return null;
        var signatures = McfppSymbolResolver.findCallables(element);
        if (signatures.isEmpty() || call.arguments().stream().anyMatch(argument -> McfppTypes.assignmentOffset(argument.text()) >= 0))
            return null;
        var types = McfppArgumentInference.inferTypes(file, call.arguments());
        for (var signature : signatures) {
            var params = signature.parameters();
            long required = params.stream().filter(range -> McfppTypes.assignmentOffset(range.substring(signature.signature())) < 0).count();
            if (call.argumentCount() < required || call.argumentCount() > params.size()) continue;
            boolean mismatch = false;
            for (int i = 0; i < types.size(); i++) {
                String parameter = McfppParameterSyntax.declaration(params.get(i).substring(signature.signature())).text();
                int colon = McfppTypes.annotationOffset(parameter);
                if (colon < 0) continue;
                String expected = McfppTypes.typeText(parameter.substring(colon + 1));
                if (expected != null && definitelyDifferent(StructuralTypes.compact(expected), types.get(i))) {
                    mismatch = true;
                    break;
                }
            }
            if (!mismatch) return null;
        }
        return "Factory argument mismatch: expected " + String.join(" or ",
                signatures.stream().map(McfppCallableInfo::signature).toList()) + "; found (" +
                String.join(", ", types) + ")";
    }

    private static boolean definitelyDifferent(String expected, String actual) {
        if (expected.endsWith("?")) expected = expected.substring(0, expected.length() - 1);
        return NUMERIC.contains(expected) && SCALAR.contains(actual) ||
                SCALAR.contains(expected) && NUMERIC.contains(actual);
    }
}
