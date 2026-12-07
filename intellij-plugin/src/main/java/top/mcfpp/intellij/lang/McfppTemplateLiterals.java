package top.mcfpp.intellij.lang;

import com.intellij.codeInsight.completion.CompletionResultSet;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import top.mcfpp.language.TemplateLiterals;
import top.mcfpp.language.EntityBuiltins;
import top.mcfpp.language.EnumProperties;
import top.mcfpp.language.StructuralTypes;

import java.util.*;
import java.util.regex.Pattern;

/** Binds the shared literal context to cached PSI declarations, including attached libraries. */
final class McfppTemplateLiterals implements TemplateLiterals.Resolver {
    record Field(PsiFile file, McfppSymbol symbol, String type) {}
    record EnumAccess(PsiFile file, McfppSymbol owner, List<McfppSymbol> members,
                      List<McfppSymbol> selected, boolean value) {}

    static EnumAccess enumAccess(PsiFile file, String receiver, int offset) {
        var context = new McfppTemplateLiterals(file);
        if (receiver == null) {
            var types = context.literals.expectedValueTypes(offset).stream().distinct().toList();
            if (types.size() != 1) return null;
            String type = types.getFirst();
            return McfppLiteralTypes.alternatives(type).stream().anyMatch(context::isLiteralType)
                    ? null : context.enumType(type, false);
        }
        if (context.model.visibleLocalSymbols(McfppNames.canonical(receiver), offset).isEmpty()) {
            var declaration = context.enumType(receiver, false);
            if (declaration != null) return declaration;
        }
        return context.enumType(context.valueType(receiver, offset), true);
    }

    private EnumAccess enumType(String type, boolean value) {
        if (type == null) return null;
        List<String> alternatives = McfppLiteralTypes.alternatives(type);
        if (alternatives.size() == 1) return singleEnumType(alternatives.getFirst(), value);
        EnumAccess common = null;
        var selected = new LinkedHashSet<McfppSymbol>();
        for (String alternative : alternatives) {
            var branch = singleEnumType(alternative, value);
            if (branch == null || common != null &&
                    (!branch.owner.equals(common.owner) || !branch.file.equals(common.file))) return null;
            common = branch;
            selected.addAll(branch.selected);
        }
        return common == null ? null : new EnumAccess(common.file, common.owner, common.members, List.copyOf(selected), value);
    }

    private EnumAccess singleEnumType(String type, boolean value) {
        if (!QUALIFIED_NAME.matcher(type).matches()) return null;
        var target = typeDefinition(type, file, model);
        String member = null;
        int dot = McfppTypes.memberSeparator(type);
        if (target == null && dot > McfppTypes.lastTokenOffset(type, McfppTokenTypes.COLON)) {
            target = typeDefinition(type.substring(0, dot).strip(), file, model);
            member = McfppNames.canonical(type.substring(dot + 1).strip());
        }
        if (target == null) return null;
        var declarations = McfppFileModels.get(target.getContainingFile());
        var owner = declarations.declarationAt(target.getTextOffset());
        if (owner == null || owner.kind() != McfppSymbolKind.ENUM) return null;
        var members = declarations.symbols().stream().filter(it ->
                it.kind() == McfppSymbolKind.ENUM_MEMBER && owner.name().equals(it.owner())).toList();
        if (member == null) return new EnumAccess(target.getContainingFile(), owner, members, members, value);
        String name = member;
        var selected = members.stream().filter(it -> it.name().equals(name)).toList();
        return selected.isEmpty() ? null : new EnumAccess(target.getContainingFile(), owner, members, selected, true);
    }
    private static final String NAME = "(?:[\\p{L}_$][\\p{L}\\p{N}_$]*|`[^`\\r\\n]+`)";
    private static final Pattern QUALIFIED_NAME = Pattern.compile(NAME + "(?:\\s*[.:]\\s*" + NAME + ")*");
    private final PsiFile file;
    private final McfppFileModel model;
    private final TemplateLiterals literals;
    private final Map<String, List<Field>> schemas = new HashMap<>();
    private final Map<PsiFile, McfppFileModel> libraryModels = new HashMap<>();
    private final String targetVersion;
    private final Set<McfppSymbol> enumDataStack;

    private McfppTemplateLiterals(PsiFile file) {
        this(file, new HashSet<>());
    }

    private McfppTemplateLiterals(PsiFile file, Set<McfppSymbol> enumDataStack) {
        this.file = file;
        this.model = McfppFileModels.get(file);
        this.enumDataStack = enumDataStack;
        targetVersion = McfppNamespaceResolver.infer(file).targetVersion();
        literals = new TemplateLiterals(McfppFileModels.activeSource(file), this);
    }

    static String enumDataType(EnumAccess enumeration) {
        return new McfppTemplateLiterals(enumeration.file).payloadType(enumeration);
    }

    private String payloadType(EnumAccess enumeration) {
        var origin = enumeration.file.equals(file) ? this : new McfppTemplateLiterals(enumeration.file, enumDataStack);
        return McfppEnumData.type(enumeration.selected, enumDataStack, origin::enumValueType, origin::widenEnumData);
    }

    private String widenEnumData(String type) {
        var enumeration = enumType(type, true);
        return enumeration == null ? McfppLiteralTypes.scalarBase(type) : McfppEnumData.spelling(enumeration.owner);
    }

    private String enumValueType(String expression, int offset) {
        String type = valueType(expression, offset);
        if (type == null) return null;
        if (!type.equals(expression) || McfppLiteralTypes.scalar(type) != null ||
                typeDefinition(type, file, model) != null || enumType(type, true) != null) return qualify(type, file, model);
        return null;
    }

    static boolean complete(PsiFile file, int offset, CompletionResultSet result) {
        var context = new McfppTemplateLiterals(file);
        var literal = context.literals.at(offset);
        if (literal == null) return false;
        var site = context.literals.keySite(literal, offset);
        if (site == null || context.literals.templateTypes(literal).isEmpty()) return false;
        var candidates = context.literals.bestTypes(literal);
        for (var field : context.literals.completions(literal, site)) {
            Field declaration = candidates.stream().flatMap(type -> context.fieldSymbols(type, new HashSet<>()).stream())
                    .filter(it -> it.symbol.name().equals(field.name())).findFirst().orElseThrow();
            PsiElement target = McfppSymbolResolver.elementFor(declaration.file, declaration.symbol);
            var lookup = target == null ? LookupElementBuilder.create(McfppNames.spelling(field.name())) : LookupElementBuilder.create(target, McfppNames.spelling(field.name()));
            result.addElement(lookup.withTypeText(field.type(), true)
                    .withIcon(McfppCompletionContributor.icon(McfppSymbolKind.FIELD))
                    .withTailText(field.hasDefault() ? " (default)" : field.type().endsWith("?") ? " (optional)" : " (required)", true)
                    .withInsertHandler((insertion, item) -> {
                        int tail = insertion.getTailOffset();
                        var document = insertion.getDocument();
                        int keyStart = site.start();
                        char first = document.getCharsSequence().charAt(keyStart);
                        if (first == '\'' || first == '"') {
                            int keyEnd = keyStart + 1;
                            while (keyEnd < document.getTextLength() && document.getCharsSequence().charAt(keyEnd) != first) keyEnd++;
                            if (keyEnd == document.getTextLength()) keyEnd = tail - 1;
                            document.replaceString(keyStart, keyEnd + 1, field.name());
                            tail = keyStart + field.name().length();
                        } else {
                            int keyEnd = tail;
                            while (keyEnd < document.getTextLength() && Character.isUnicodeIdentifierPart(document.getCharsSequence().charAt(keyEnd))) keyEnd++;
                            if (keyEnd > tail) document.deleteString(tail, keyEnd);
                        }
                        insertion.setTailOffset(tail);
                        int next = tail;
                        while (next < document.getTextLength() && Character.isWhitespace(document.getCharsSequence().charAt(next))) next++;
                        if (next >= document.getTextLength() || document.getCharsSequence().charAt(next) != ':') {
                            document.insertString(tail, ": ");
                            insertion.setTailOffset(tail + 2);
                            insertion.getEditor().getCaretModel().moveToOffset(tail + 2);
                        } else insertion.getEditor().getCaretModel().moveToOffset(tail);
                        if (insertion.getCompletionChar() == ':') insertion.setAddCompletionChar(false);
                    }));
        }
        result.stopHere();
        return true;
    }

    static String expressionType(PsiFile file, String expression, int offset) {
        var context = new McfppTemplateLiterals(file);
        String type = McfppLiteralTypes.scalarBase(context.valueType(expression, offset));
        return type == null ? null : context.qualify(type, file, context.model);
    }

    static List<String> expectedLiteralValues(PsiFile file, int offset) {
        var context = new McfppTemplateLiterals(file);
        return context.literals.expectedValueTypes(offset).stream().flatMap(type -> McfppLiteralTypes.alternatives(type).stream())
                .filter(context::isLiteralType)
                .distinct().toList();
    }

    private boolean isLiteralType(String type) {
        if (McfppLiteralTypes.scalar(type) != null) return true;
        return McfppTypes.memberSeparator(type) > McfppTypes.lastTokenOffset(type, McfppTokenTypes.COLON) &&
                enumType(type, false) != null;
    }

    static List<TemplateLiterals.Problem> literalDiagnostics(McfppFile file) {
        var context = new McfppTemplateLiterals(file);
        return context.literals.diagnostics().stream()
                .filter(problem -> context.literals.expectedValueTypes(problem.start()).stream()
                        .anyMatch(type -> McfppLiteralTypes.alternatives(type).stream().anyMatch(context::isLiteralType)))
                .toList();
    }

    static List<Field> memberFields(PsiFile file, String type, int offset) {
        var context = new McfppTemplateLiterals(file);
        return context.visibleFields(type, offset);
    }

    static String entityDataType(PsiFile file, String type) {
        return new McfppTemplateLiterals(file).entityDataType(type);
    }

    private String entityDataType(String type) {
        String template = EntityBuiltins.entityRefTemplate(type);
        if (template == null && !EntityBuiltins.isEntity(type)) return null;
        String kind = template == null ? type : McfppCompletionContributor.entityKind(model, template);
        String schema = EntityBuiltins.nbtSchema(kind, name -> typeDefinition(name, file, model) != null);
        return "NBTView<" + schema + ">";
    }

    private List<Field> visibleFields(String type, int offset) {
        String schema = McfppTypes.nbtArgument(type);
        List<Field> fields = fieldSymbols(schema == null ? type : schema, new HashSet<>());
        if (fields == null) return List.of();
        return fields.stream()
                .filter(field -> accessible(field, offset))
                .filter(field -> schema == null || !hasModifier(field.symbol, Set.of("const")))
                .map(field -> schema == null ? field : new Field(field.file, field.symbol, "NBTRef<" + field.type + ">"))
                .toList();
    }

    private McfppFileModel ownerModel(PsiFile ownerFile) {
        if (ownerFile.equals(file) || targetVersion.equals(McfppNamespaceResolver.infer(ownerFile).targetVersion())) {
            return McfppFileModels.get(ownerFile);
        }
        return libraryModels.computeIfAbsent(ownerFile, owner -> {
            var original = McfppFileModels.get(owner);
            return McfppFileModel.parse(owner.getViewProvider().getContents(), targetVersion).withNamespace(original.namespace());
        });
    }

    static List<PsiElement> memberTargets(PsiFile file, int offset, String name) {
        return memberFieldsAt(file, offset, name, false).stream()
                .map(field -> McfppSymbolResolver.elementFor(field.file, field.symbol)).filter(Objects::nonNull).toList();
    }

    static Field projectedField(PsiElement usage) {
        var fields = memberFieldsAt(usage.getContainingFile(), usage.getTextOffset(), McfppNames.canonical(usage.getText()), true);
        return fields.isEmpty() ? null : fields.getFirst();
    }

    private static List<Field> memberFieldsAt(PsiFile file, int offset, String name, boolean projectedOnly) {
        String source = file.getViewProvider().getContents().toString();
        int separator = offset - 1;
        while (separator >= 0 && Character.isWhitespace(source.charAt(separator))) separator--;
        String receiver = McfppTypes.memberReceiver(file, separator);
        if (receiver == null) return List.of();
        String type = expressionType(file, receiver, offset);
        PsiElement leaf = file.findElementAt(offset);
        if (leaf == null) return List.of();
        int after = offset + leaf.getTextLength();
        while (after < source.length() && Character.isWhitespace(source.charAt(after))) after++;
        if (after < source.length() && "(<{".indexOf(source.charAt(after)) >= 0 &&
                McfppAddressMembers.member(type, name) != null) return List.of();
        if (type == null || projectedOnly && McfppTypes.nbtArgument(type) == null) return List.of();
        return memberFields(file, type, offset).stream().filter(field -> field.symbol.name().equals(name)).toList();
    }

    /** Null means this is not a typed literal key. Empty means an unknown key in a typed literal. */
    static List<PsiElement> fieldTargets(PsiFile file, int offset) {
        if (!(file instanceof McfppFile)) return null;
        var context = new McfppTemplateLiterals(file);
        var literal = context.literals.at(offset);
        if (literal == null || context.literals.templateTypes(literal).isEmpty()) return null;
        var entry = context.literals.entries(literal).stream()
                .filter(it -> it.colon() >= 0 && it.keyStart() <= offset && offset <= it.keyEnd()).findFirst().orElse(null);
        if (entry == null) return null;
        return context.literals.bestTypes(literal).stream()
                .flatMap(type -> context.fieldSymbols(type, new HashSet<>()).stream())
                .filter(it -> it.symbol.name().equals(entry.name()))
                .map(it -> McfppSymbolResolver.elementFor(it.file, it.symbol)).filter(Objects::nonNull).distinct().toList();
    }

    @Override public List<TemplateLiterals.Field> fields(String type, int offset) {
        List<Field> fields = fieldSymbols(type, new HashSet<>());
        return fields == null ? null : fields.stream().map(it -> new TemplateLiterals.Field(
                it.symbol.name(), it.type, it.symbol.signature().contains("="), accessible(it, offset))).toList();
    }

    private boolean accessible(Field field, int offset) {
        if (!hasModifier(field.symbol, Set.of("private", "protected"))) return true;
        return field.file.equals(file) && model.symbols().stream().anyMatch(it -> it.kind().isType() &&
                it.name().equals(field.symbol.owner()) && it.contains(offset));
    }

    private static boolean hasModifier(McfppSymbol symbol, Set<String> modifiers) {
        for (var token : McfppTokenScanner.lex(symbol.signature()).tokens()) {
            if (modifiers.contains(token.text())) return true;
            if ("var".equals(token.text()) || "const".equals(token.text())) break;
        }
        return false;
    }

    private List<Field> fieldSymbols(String type, Set<String> seen) {
        type = type.strip().replaceFirst("\\?$", "");
        if (!seen.add(type)) return null;
        if (schemas.containsKey(type)) return schemas.get(type);
        var objectFields = top.mcfpp.language.StructuralTypes.fields(type);
        if (objectFields != null) {
            List<Field> fields = new ArrayList<>();
            int origin = Math.max(0, file.getText().indexOf(type));
            for (var field : objectFields) {
                int nameOffset = file.getText().indexOf(field.name(), origin);
                if (nameOffset < 0) nameOffset = origin;
                var symbol = new McfppSymbol(McfppSymbolKind.FIELD, field.name(), model.namespace(), null,
                        nameOffset, nameOffset, nameOffset + field.name().length(), -1, nameOffset + field.name().length(),
                        0, file.getTextLength(), "var " + field.name() + ": " + field.type(), null);
                fields.add(new Field(file, symbol, field.type()));
            }
            return fields;
        }
        for (char operator : new char[]{'|', '&'}) {
            var components = top.mcfpp.language.StructuralTypes.components(type, operator);
            if (components.isEmpty()) continue;
            List<List<Field>> branches = new ArrayList<>();
            for (String component : components) {
                var branch = fieldSymbols(component, new HashSet<>(seen));
                if (branch == null) return null;
                branches.add(branch);
            }
            Map<String, List<Field>> grouped = new LinkedHashMap<>();
            for (var branch : branches) for (var field : branch) grouped.computeIfAbsent(field.symbol.name(), key -> new ArrayList<>()).add(field);
            List<Field> fields = new ArrayList<>();
            for (var entry : grouped.entrySet()) {
                if (operator == '|' && branches.stream().anyMatch(branch -> branch.stream().noneMatch(field -> field.symbol.name().equals(entry.getKey())))) continue;
                var first = entry.getValue().getFirst();
                var types = entry.getValue().stream().map(Field::type).distinct().toList();
                fields.add(new Field(first.file, first.symbol, types.size() == 1 ? types.getFirst() : "(" + String.join(" " + operator + " ", types) + ")"));
            }
            return fields;
        }
        PsiElement target = typeDefinition(type, file, model);
        if (target == null) return null;
        PsiFile ownerFile = target.getContainingFile();
        McfppFileModel ownerModel = ownerModel(ownerFile);
        McfppSymbol owner = ownerModel.declarationAt(target.getTextOffset());
        if (owner == null) return null;
        if (owner.kind() == McfppSymbolKind.TYPE_ALIAS) {
            var alias = Pattern.compile("(?s)\\btypealias\\s+(.+?)\\s+as\\s+").matcher(owner.signature());
            return !alias.find() ? null : fieldSymbols(qualify(alias.group(1).strip(), ownerFile, ownerModel), seen);
        }
        if (!owner.signature().matches("(?s)^(?:(?:abstract|final)\\s+)?data\\b.*")) return null;
        Map<String, String> substitutions = new HashMap<>();
        var headerTokens = McfppTokenScanner.lex(owner.signature()).tokens();
        int nameToken = McfppTokenScanner.nextIdentifier(headerTokens, 1, headerTokens.size());
        if (nameToken < 0) return null;
        String head = owner.signature().substring(headerTokens.get(nameToken).end()).strip();
        if (head.startsWith("<")) {
            int end = matchingAngle(head);
            if (end >= 0) {
                List<String> parameters = splitTypes(head.substring(1, end));
                int generic = McfppTypes.genericOffset(type);
                List<String> arguments = generic >= 0 && type.endsWith(">")
                        ? splitTypes(type.substring(generic + 1, type.length() - 1)) : List.of();
                for (int i = 0; i < Math.min(parameters.size(), arguments.size()); i++)
                    substitutions.put(parameterName(parameters.get(i)), arguments.get(i));
                head = head.substring(end + 1).strip();
            }
        }
        List<Field> fields = new ArrayList<>();
        for (McfppSymbol symbol : ownerModel.symbols()) {
            if (symbol.kind() != McfppSymbolKind.FIELD || !owner.name().equals(symbol.owner()) ||
                    hasModifier(symbol, Set.of("static", "entity"))) continue;
            String fieldType = declaredType(symbol.signature());
            if (fieldType == null) fieldType = "any";
            fields.add(new Field(ownerFile, symbol, qualify(substitute(fieldType, substitutions), ownerFile, ownerModel)));
        }
        if (head.startsWith(":")) for (String parent : splitTypes(head.substring(1))) {
            List<Field> inherited = fieldSymbols(qualify(substitute(parent, substitutions), ownerFile, ownerModel), new HashSet<>(seen));
            if (inherited != null) for (Field field : inherited)
                if (fields.stream().noneMatch(it -> it.symbol.name().equals(field.symbol.name()))) fields.add(field);
        }
        schemas.put(type, List.copyOf(fields));
        return schemas.get(type);
    }

    private PsiElement typeDefinition(String type, PsiFile contextFile, McfppFileModel contextModel) {
        int generic = McfppTypes.genericOffset(type);
        String base = type.substring(0, generic < 0 ? type.length() : generic).strip().replaceFirst("\\?$", "");
        if (!QUALIFIED_NAME.matcher(base).matches()) return null;
        int separator = McfppTypes.lastTokenOffset(base, McfppTokenTypes.COLON);
        String name = McfppNames.canonical(base.substring(separator + 1).strip());
        String namespace = separator < 0 ? null : base.substring(0, separator).strip();
        if (namespace != null) for (var imported : contextModel.imports())
            if (imported.isWildcard() && namespace.equals(imported.alias())) { namespace = imported.namespace(); break; }
        for (var imported : contextModel.imports()) if (imported.exposes(name) && !imported.isWildcard()) {
            name = imported.originalName(name); namespace = imported.namespace(); break;
        }
        for (McfppSymbol symbol : contextModel.symbols()) if (symbol.kind().isType() && symbol.name().equals(name) &&
                (namespace == null || namespace.equals(symbol.namespace()))) return McfppSymbolResolver.elementFor(contextFile, symbol);
        for (PsiElement element : McfppSymbolResolver.findTypes(file.getProject(), name, true)) {
            var symbol = McfppFileModels.get(element.getContainingFile()).declarationAt(element.getTextOffset());
            if (symbol != null && (namespace != null ? namespace.equals(symbol.namespace()) :
                    contextModel.namespace().equals(symbol.namespace()) || contextModel.importExposes(symbol.namespace(), symbol.name(), base) ||
                            McfppStandardLibrary.isImplicitNamespace(symbol.namespace()))) return element;
        }
        return null;
    }

    private String qualify(String type, PsiFile contextFile, McfppFileModel contextModel) {
        PsiElement target = typeDefinition(type, contextFile, contextModel);
        if (target == null) return type;
        var symbol = McfppFileModels.get(target.getContainingFile()).declarationAt(target.getTextOffset());
        int generic = McfppTypes.genericOffset(type);
        if (symbol == null) return type;
        String name = (symbol.namespace().isEmpty() ? "" : symbol.namespace() + ":") + McfppNames.spelling(symbol.name());
        return name + (generic < 0 ? type.endsWith("?") ? "?" : "" : type.substring(generic));
    }

    @Override public List<String> argumentTypes(int expressionStart) {
        var call = McfppCallContext.atCaret(file, expressionStart);
        if (call == null) return List.of();
        var before = file.getText().substring(call.openParenthesis().getTextOffset() + 1, expressionStart);
        var tokens = McfppTokenScanner.lex(before).tokens();
        String argumentName = tokens.size() >= 2 && tokens.getLast().text().equals("=") &&
                tokens.get(tokens.size() - 2).type() == McfppTokenTypes.IDENTIFIER
                ? tokens.get(tokens.size() - 2).name() : null;
        List<McfppCallableInfo> callables = new ArrayList<>(McfppSymbolResolver.findCallables(call.callee()));
        List<PsiElement> targets = McfppSymbolResolver.resolve(call.callee());
        Map<String, PsiFile> origins = new HashMap<>();
        for (PsiElement target : targets) {
            var symbol = McfppFileModels.get(target.getContainingFile()).declarationAt(target.getTextOffset());
            if (symbol != null) origins.put(symbol.signature(), target.getContainingFile());
            if (symbol != null && (symbol.kind() == McfppSymbolKind.VARIABLE || symbol.kind() == McfppSymbolKind.PARAMETER)) {
                String type = McfppTypes.declaredType(symbol);
                if (type != null && type.startsWith("(") && type.contains("->"))
                    callables.add(McfppCallableInfo.fromSignature("func value" + type));
            }
        }
        List<String> result = new ArrayList<>();
        for (var callable : callables) {
            PsiFile origin = origins.getOrDefault(callable.signature(), file);
            McfppFileModel originModel = McfppFileModels.get(origin);
            Map<String, String> substitutions = new HashMap<>();
            int generic = callable.signature().indexOf('<');
            int normal = callable.signature().indexOf('(');
            if (generic >= 0 && generic < normal) {
                String suffix = callable.signature().substring(generic);
                int end = matchingAngle(suffix);
                if (end >= 0) {
                    var names = splitTypes(suffix.substring(1, end));
                    for (int i = 0; i < Math.min(names.size(), call.readOnlyArguments().size()); i++)
                        substitutions.put(parameterName(names.get(i)), call.readOnlyArguments().get(i).text());
                }
            }
            var parameters = callable.parameters();
            for (int i = 0; i < parameters.size(); i++) {
                String parameter = McfppParameterSyntax.declaration(parameters.get(i).substring(callable.signature())).text();
                String name = parameterName(parameter);
                if (argumentName == null ? i != call.currentArgument() : !argumentName.equals(name)) continue;
                String type = declaredType(parameter);
                if (type == null && !parameter.contains(":")) type = parameter.strip();
                if (type != null) result.add(qualify(substitute(type, substitutions), origin, originModel));
            }
        }
        return result;
    }

    @Override public String valueType(String expression, int offset) {
        expression = expression.strip();
        if (expression.endsWith("!!")) expression = expression.substring(0, expression.length() - 2).strip();
        var locals = model.visibleLocalSymbols(McfppNames.canonical(expression), offset);
        if (!locals.isEmpty()) {
            var local = locals.getFirst();
            String declared = McfppTypes.declaredType(local);
            if (declared != null) return declared;
            if (local.kind() == McfppSymbolKind.VARIABLE || local.kind() == McfppSymbolKind.FIELD) {
                int equals = McfppTypes.assignmentOffset(local.signature());
                if (equals >= 0 && local.nameOffset() < offset) {
                    String initializer = McfppTypes.typeText(local.signature().substring(equals + 1));
                    if (initializer == null) return null;
                    String inferred = valueType(initializer, local.nameOffset() - 1);
                    if (inferred != null) {
                        if (hasModifier(local, Set.of("const"))) return inferred;
                        if (McfppTypes.nbtArgument(inferred) != null || McfppLiteralTypes.scalar(inferred) != null ||
                                top.mcfpp.language.VectorTypes.parse(inferred) != null ||
                                enumType(inferred, true) != null) return widenEnumData(inferred);
                    }
                }
            }
            if ("<lambda>".equals(local.owner())) {
                String receiver = top.mcfpp.language.MemberExpressions.tryReadReceiver(file.getText(), local.scopeStart());
                if (receiver != null) {
                    String ref = valueType(receiver, local.scopeStart() - 1);
                    if (ref != null && ref.startsWith("NBTRef<") && ref.endsWith(">")) return ref.substring(7, ref.length() - 1);
                }
            }
        }
        String reference = top.mcfpp.language.NbtBuiltins.referenceFactoryType(expression);
        if (reference != null) return reference;
        String returned = callResult(expression, null, null, offset);
        if (returned != null) return returned;
        String literal = McfppLiteralTypes.valueSpelling(expression);
        if (literal != null) return literal;
        if (top.mcfpp.language.VectorTypes.nativeOperations(targetVersion)) {
            String vector = McfppVectorExpressions.arithmetic(expression, part -> valueType(part, offset));
            if (vector != null) return vector;
        }
        if (expression.equals("null")) return "null";
        var constructor = CONSTRUCTOR.matcher(expression);
        if (constructor.lookingAt() && top.mcfpp.language.MemberExpressions.endsAtCall(expression, constructor.end() - 1)
                && typeDefinition(constructor.group(1), file, model) != null) return constructor.group(1);
        String indexed = indexType(expression, offset);
        if (indexed != null) return indexed;
        int separator = McfppTypes.memberSeparator(expression);
        if (separator > 0) {
            String receiver = memberReceiver(expression, separator);
            String memberText = expression.substring(separator + 1).strip();
            String member = McfppNames.canonical(memberText);
            String owner = valueType(receiver, offset);
            var declaration = model.visibleLocalSymbols(McfppNames.canonical(receiver), offset).isEmpty()
                    ? enumType(receiver, false) : null;
            if (declaration != null && !declaration.value) {
                return declaration.members.stream().anyMatch(it -> it.name().equals(member))
                        ? McfppEnumData.spelling(declaration.owner) + "." + McfppNames.spelling(member) : null;
            }
            var enumeration = enumType(owner, true);
            if (enumeration != null) {
                return EnumProperties.type(member, "data".equals(member) ? payloadType(enumeration) : null);
            }
            if (owner != null) {
                owner = McfppLiteralTypes.scalarBase(owner);
                if (McfppTypes.nbtArgument(owner) != null) {
                    var call = NBT_PROJECTION.matcher(memberText);
                    if (call.matches()) {
                        var operation = McfppAddressMembers.member(owner, McfppNames.canonical(call.group(1)));
                        if (operation != null) {
                            return operation.instantiate(operation.returnType(), McfppTypes.nbtArgument(owner), call.group(2).strip());
                        }
                    }
                }
                String dat = datCallType(memberText, owner, null);
                if (dat != null) return dat;
                var contextMethod = top.mcfpp.language.ContextBuiltins.members(owner).stream().filter(entry ->
                        entry.function() && memberText.strip().startsWith(entry.name() + "(")).findFirst();
                if (contextMethod.isPresent()) return contextMethod.get().type();
                String method = callResult(memberText, owner, null, offset);
                if (method != null) return method;
                if ("executor".equals(member) && top.mcfpp.language.ContextBuiltins.isSubtype(owner, "EntityContext")) {
                    String executor = executorType(receiver, offset);
                    if (executor != null) return executor;
                }
                for (Field field : visibleFields(owner, offset)) if (field.symbol.name().equals(member)) return field.type;
                var builtin = EntityBuiltins.member(owner, member);
                if (builtin != null) return builtin.type();
            }
        }
        String inferred = McfppTypes.receiverType(expression, model, offset);
        return expression.equals(inferred) && typeDefinition(expression, file, model) == null ? null : inferred;
    }
    private static final Pattern CONSTRUCTOR = Pattern.compile("(" + NAME + "(?:[.:]" + NAME + ")*(?:<[^()]*>)?)\\s*\\(");
    private static final Pattern NBT_PROJECTION = Pattern.compile("(?s)(`?[\\p{L}\\p{N}_]+`?)\\s*<(.+)>\\s*\\(.*\\)");

    @Override public String valueType(String expression, int offset, String expected) {
        expression = expression.strip();
        int dot = McfppTypes.memberSeparator(expression);
        String owner = null;
        String call = expression;
        if (dot >= 0) {
            owner = valueType(memberReceiver(expression, dot), offset);
            call = expression.substring(dot + 1).strip();
            String dat = datCallType(call, owner, expected);
            if (dat != null) return dat;
        }
        String inferred = dot >= 0 && owner == null ? null :
                callResult(call, owner, expected, offset);
        String actual = inferred == null ? valueType(expression, offset) : inferred;
        if (actual != null && isAssignable(expected, actual)) return actual;
        String contextual = McfppLiteralTypes.contextualDecimal(expected, expression);
        return contextual == null ? actual : contextual;
    }

    private String datCallType(String member, String owner, String expected) {
        String defaultView = entityDataType(owner);
        return top.mcfpp.language.NbtBuiltins.datCallType(member, owner, expected,
                defaultView == null ? "NBTView<nbt>" : defaultView);
    }

    private String callResult(String call, String owner, String expected, int offset) {
        if (top.mcfpp.language.VectorTypes.nativeOperations(targetVersion)) {
            String vector = McfppVectorExpressions.result(call, owner);
            if (vector != null) return vector;
        }
        return McfppCallableInfo.resultOf(model, call, owner, expected, argument -> valueType(argument, offset),
                (type, member) -> visibleFields(type, offset).stream()
                        .filter(field -> field.symbol.name().equals(member)).map(Field::type).findFirst().orElse(null));
    }

    @Override public String assignmentType(String expression, int offset) {
        String type = valueType(expression, offset);
        if (type == null || !type.startsWith("NBTRef<")) return type;
        if (indexType(expression, offset) != null) return McfppTypes.nbtArgument(type);
        int dot = McfppTypes.memberSeparator(expression);
        if (dot < 0) return type;
        String receiver = valueType(memberReceiver(expression, dot), offset);
        if (McfppTypes.nbtArgument(receiver) == null) return type;
        String name = McfppNames.canonical(expression.substring(dot + 1).strip());
        return visibleFields(receiver, offset).stream().anyMatch(field -> name.equals(field.symbol.name()))
                ? McfppTypes.nbtArgument(type) : type;
    }

    private static String memberReceiver(String expression, int dot) {
        int end = dot > 0 && expression.charAt(dot - 1) == '?' ? dot - 1 : dot;
        return expression.substring(0, end);
    }

    private String executorType(String receiver, int offset) {
        var locals = model.visibleLocalSymbols(McfppNames.canonical(receiver.strip()), offset);
        if (locals.isEmpty() || !"<lambda>".equals(locals.getFirst().owner())) return null;
        int block = locals.getFirst().scopeStart();
        String source = file.getViewProvider().getContents().subSequence(0, block).toString();
        var matcher = CONTEXT_RECEIVER.matcher(source);
        if (!matcher.find()) return null;
        String entity = top.mcfpp.language.MemberExpressions.receiverBefore(source, matcher.start());
        return entity == null ? null : valueType(entity, block - 1);
    }

    private static final Pattern CONTEXT_RECEIVER = Pattern.compile("\\.\\s*(?:withEntityCtx|forEach|forEachAt)\\s*(?:\\(\\s*\\))?\\s*$");

    private String indexType(String expression, int offset) {
        if (!expression.endsWith("]")) return null;
        var tokens = McfppTokenScanner.lex(expression).tokens();
        int depth = 0;
        for (int i = tokens.size() - 1; i >= 0; i--) {
            var token = tokens.get(i);
            if (token.type() == McfppTokenTypes.RIGHT_BRACKET) depth++;
            if (token.type() == McfppTokenTypes.LEFT_BRACKET && --depth == 0 && token.start() > 0) {
                String type = valueType(expression.substring(0, token.start()), offset);
                return McfppTypes.indexType(type);
            }
        }
        return null;
    }

    @Override public List<String> returnTypes(int offset) {
        return model.symbols().stream().filter(it -> it.contains(offset) &&
                (it.kind() == McfppSymbolKind.FUNCTION || it.kind() == McfppSymbolKind.CONSTRUCTOR))
                .min(Comparator.comparingInt(it -> it.endOffset() - it.declarationStart()))
                .map(it -> it.kind() == McfppSymbolKind.CONSTRUCTOR ? it.owner() : McfppCallableInfo.from(it).returnType())
                .map(List::of).orElse(List.of());
    }
    @Override public boolean isAssignable(String expected, String actual) {
        if (actual.equals("null")) return expected.endsWith("?") || expected.equals("any");
        if (actual.endsWith("?") && !expected.endsWith("?") && !expected.equals("any")) return false;
        var expectedMembers = McfppLiteralTypes.alternatives(expected);
        return McfppLiteralTypes.alternatives(actual).stream().allMatch(member ->
                expectedMembers.stream().anyMatch(target -> accepts(target, member)));
    }
    private boolean accepts(String expected, String actual) {
        if (expected.equals(actual) || expected.equals("any")) return true;
        var expectedLiteral = McfppLiteralTypes.scalar(expected);
        var actualLiteral = McfppLiteralTypes.scalar(actual);
        if (expectedLiteral != null) return expectedLiteral.equals(actualLiteral);
        if (actualLiteral != null) actual = actualLiteral.type();
        var expectedEnum = enumType(expected, true);
        if (expectedEnum != null) {
            var actualEnum = enumType(actual, true);
            return actualEnum != null && expectedEnum.file.equals(actualEnum.file) &&
                    expectedEnum.owner.equals(actualEnum.owner) && expectedEnum.selected.containsAll(actualEnum.selected);
        }
        return expected.equals(actual) || expected.endsWith(":" + actual) ||
                List.of("float", "double", "long").contains(expected) && actual.equals("int");
    }
    private static String declaredType(String signature) {
        int colon = McfppTypes.annotationOffset(signature);
        return colon < 0 ? null : McfppTypes.typeText(signature.substring(colon + 1));
    }
    private static String parameterName(String declaration) {
        var tokens = McfppTokenScanner.lex(declaration).tokens();
        return tokens.isEmpty() ? "" : tokens.getFirst().name();
    }
    static String substitute(String type, Map<String, String> substitutions) {
        if (substitutions.isEmpty()) return type;
        var result = new StringBuilder(type);
        for (var token : McfppTokenScanner.lex(type).tokens().reversed()) {
            if (token.type() != McfppTokenTypes.IDENTIFIER) continue;
            String replacement = substitutions.get(token.name());
            if (replacement != null) result.replace(token.start(), token.end(), replacement);
        }
        return result.toString();
    }
    private static int matchingAngle(String text) {
        int depth = 0;
        for (var token : McfppTokenScanner.lex(text).tokens()) {
            if (token.text().equals("<")) depth++;
            if (token.text().equals(">") && --depth == 0) return token.start();
        }
        return -1;
    }
    private static List<String> splitTypes(String text) {
        return top.mcfpp.language.StructuralTypes.split(text, ',');
    }
}
