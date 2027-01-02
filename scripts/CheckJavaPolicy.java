import com.sun.source.doctree.DocTree;
import com.sun.source.doctree.ReferenceTree;
import com.sun.source.doctree.UnknownBlockTagTree;
import com.sun.source.tree.*;
import com.sun.source.util.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.lang.model.element.*;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;

/** Run on the build JDK. Parse standalone consumers without putting their dependencies in core. */
final class CheckJavaPolicy extends TreePathScanner<Void, Void> {
    private enum Sources { LIBRARY, CORE_TEST, OTHER }

    private static final String ROOT = "io.github.monadrome.parallelinscope";
    private static final Set<String> PREPARATION = Set.of("TaskSubmissions", "ScopedCallable", "ExecutionPhaseHintFuture");
    private static final Set<String> BATCH = Set.of("BatchDraft", "BatchStart", "MappedBatch", "CombinedBatch", "Par.batch", "Par.batchInheriting",
            "TaskBatch", "SlidingWindowSubmitter", "QuorumRace",
            "Par.map", "Par.mapAndCombine", "Par.raceK", "Par.runBatch", "Par.runCombinedBatch", "Par.runRace", "Par.submitBatch");
    private static final Set<String> GROUP = Set.of("GroupDraft", "TaskGroupDefinition", "TaskGroupPreparation", "TaskGroupFreezer", "TaskGroup", "AdoptedSource",
            "GroupStart", "GroupStep", "CombinedGroupStep", "ParRuntime.group", "ParRuntime.groupInheriting", "ParRuntime.groupDraft",
            "ParRuntime.groupDraftInheriting", "ParRuntime.submitPreparedGroup");
    private static final Set<String> BATCH_RESULTS = Set.of("TaskBatchResult", "BatchCombinedResult", "BatchRaceResult");
    private static final Set<String> GROUP_RESULTS = Set.of("TaskGroupResult", "TaskGroupReport");
    private static final Set<String> INPUT_SETTINGS = Set.of(
            "binding", "inheritAll", "inheritNone", "inheritOnly", "inheritExcept", "baseContext");
    private static final String LOGGER = "org.slf4j.Logger";
    private static final Set<String> LOG_API = Set.of(LOGGER, "org.slf4j.LoggerFactory");
    private final DocTrees trees;
    private final Elements elements;
    private final Types types;
    private final Path root;
    private final boolean core;
    private final boolean coreTest;
    private final boolean preview;
    private final String base;
    private final Set<TypeElement> loggers = new HashSet<>();
    private final Set<Tree> joinEnclosingBlocks = new HashSet<>();
    private final Set<String> mains = new TreeSet<>();
    private int failures;

    private CheckJavaPolicy(JavacTask task, Path root, Sources source, boolean preview, String base) {
        trees = DocTrees.instance(task);
        elements = task.getElements();
        types = task.getTypes();
        this.root = root;
        core = source == Sources.LIBRARY;
        coreTest = source == Sources.CORE_TEST;
        this.preview = preview;
        this.base = base;
    }

    private CompilationUnitTree unit() {
        return getCurrentPath().getCompilationUnit();
    }

    private Path file() {
        return root.relativize(Path.of(unit().getSourceFile().toUri()));
    }

    private void fail(String message) {
        long offset = trees.getSourcePositions().getStartPosition(unit(), getCurrentPath().getLeaf());
        System.err.printf("%s:%d: %s%n", file(), unit().getLineMap().getLineNumber(offset), message);
        failures++;
    }

    private Element symbol() {
        return trees.getElement(getCurrentPath());
    }

    private boolean visible(Element symbol) {
        for (var current = symbol; current != null && !(current instanceof PackageElement);
                current = current.getEnclosingElement()) {
            var modifiers = current.getModifiers();
            if (!modifiers.contains(Modifier.PUBLIC) && !modifiers.contains(Modifier.PROTECTED)) return false;
        }
        return true;
    }

    private void documentation() {
        var doc = trees.getDocCommentTree(getCurrentPath());
        if (doc == null) return;
        if (core && visible(symbol())) {
            new DocTreePathScanner<Void, Void>() {
                @Override public Void visitReference(ReferenceTree reference, Void unused) {
                    Element target = trees.getElement(getCurrentPath());
                    if (target == null) fail("unresolved public Javadoc link " + reference);
                    else if (!visible(target)) fail("non-public Javadoc link " + reference);
                    return null;
                }
            }.scan(new DocTreePath(getCurrentPath(), doc), null);
        }
        for (var tag : doc.getBlockTags()) {
            if (tag.getKind() == DocTree.Kind.AUTHOR || (preview && tag.getKind() == DocTree.Kind.SINCE)) {
                fail("forbidden Javadoc tag " + tag.getKind());
            }
            if (tag instanceof UnknownBlockTagTree extra && extra.getTagName().equals("implNote")) {
                fail("register @implNote in the Javadoc build before enabling it");
            }
        }
    }

    @Override public Void visitCompilationUnit(CompilationUnitTree tree, Void unused) {
        String pkg = String.valueOf(tree.getPackageName());
        Path path = file();
        if (core) {
            if (!pkg.equals(ROOT) || !path.getParent().equals(Path.of("core/src/main/java", ROOT.replace('.', '/')))) {
                fail("core sources must share the root package and directory");
            }
            if (path.endsWith("package-info.java") && elements.getPackageElement(ROOT).getAnnotationMirrors()
                    .stream().noneMatch(a -> a.getAnnotationType().toString().equals("org.jspecify.annotations.NullMarked"))) {
                fail("missing JSpecify @NullMarked");
            }
        } else if (path.startsWith("demo") || path.startsWith("integrations")) {
            String prefix = path.getName(0).toString();
            if (!pkg.equals(prefix) && !pkg.startsWith(prefix + ".")) fail("expected " + prefix + " package");
            if (path.startsWith("demo/src/test/java/demo/article") && !pkg.equals("demo.article")) {
                fail("article tests belong in demo.article");
            }
        }
        return super.visitCompilationUnit(tree, unused);
    }

    @Override public Void visitClass(ClassTree tree, Void unused) {
        documentation();
        String name = tree.getSimpleName().toString();
        if (core) {
            TypeElement type = (TypeElement) symbol();
            if (name.equals("TaskId")) {
                var nested = new HashSet<String>();
                for (Element child : type.getEnclosedElements()) {
                    if (child.getKind() == ElementKind.CONSTRUCTOR && !child.getModifiers().contains(Modifier.PRIVATE)) {
                        fail("TaskId constructor must remain private");
                    }
                    if (child instanceof TypeElement sub && types.isSubtype(sub.asType(), type.asType())) {
                        nested.add(sub.getSimpleName().toString());
                        if (!sub.getModifiers().contains(Modifier.FINAL)) fail("TaskId kinds must be final");
                    }
                }
                if (!nested.equals(Set.of("Unit", "GroupRun"))) fail("TaskId kinds must remain disjoint");
            }
            if (name.endsWith("Scope") && type.getModifiers().contains(Modifier.PUBLIC)
                    && !types.isSubtype(type.asType(), elements.getTypeElement("java.lang.AutoCloseable").asType())) {
                fail("public Scope must be closeable");
            }
            if (Set.of("TaskOptions", "BatchOptions").contains(name)
                    && (!type.getModifiers().contains(Modifier.FINAL) || !type.getInterfaces().isEmpty()
                    || !type.getSuperclass().toString().equals("java.lang.Object"))) {
                fail("options must be final independent products");
            }
        } else if (getCurrentPath().getParentPath().getLeaf() instanceof CompilationUnitTree
                && file().toString().contains("/src/test/") && !file().endsWith(name + ".java")
                && tree.getMembers().stream().anyMatch(m -> m instanceof MethodTree method
                    && method.getModifiers().getAnnotations().stream().anyMatch(a ->
                    a.getAnnotationType().toString().matches("(.+\\.)?(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)")))) {
            fail("top-level test name must match file: " + name);
        }
        return super.visitClass(tree, unused);
    }

    @Override public Void visitVariable(VariableTree tree, Void unused) {
        documentation();
        if (core) {
            Element variable = symbol();
            if (variable.getKind() == ElementKind.LOCAL_VARIABLE || variable.getKind() == ElementKind.RESOURCE_VARIABLE) {
                if (nullable(variable.asType())) {
                    fail("avoid @Nullable on a local variable");
                }
            }
            if (variable.getKind().isField() && !variable.getModifiers().contains(Modifier.STATIC)) {
                String owner = variable.getEnclosingElement().getSimpleName().toString();
                String name = variable.getSimpleName().toString();
                if ((owner.endsWith("Snapshot") || owner.equals("GroupValues")) && retainsWork(variable.asType())) {
                    fail("published snapshot retains work or live execution state");
                }
                if (Set.of("BatchOptions", "TaskOptions", "TaskKey").contains(owner)
                        && !variable.getModifiers().contains(Modifier.FINAL)) fail("immutable fields required in " + owner);
                if (owner.equals("TaskKey") && !(name.equals("name") && variable.asType().toString().equals("java.lang.String"))) {
                    fail("TaskKey stores only the diagnostic name");
                }
                if (owner.equals("TaskNode") && name.equals("id")
                        && !variable.asType().toString().equals(ROOT + ".TaskId.Unit")) fail("graph requires a unit id");
                if (Set.of("TaskOptions", "BatchOptions").contains(owner)
                        && Set.of("role", "rejectEnqueue", "listeners").contains(name)) fail("forbidden option field");
            }
            if (variable.getKind().isField() && variable.asType().toString().equals(LOGGER)) {
                if (!variable.getModifiers().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL))
                        || !(tree.getInitializer() instanceof MethodInvocationTree call)
                        || !call.getMethodSelect().toString().endsWith("getLogger")) fail("use a single class logger");
            }
        }
        return super.visitVariable(tree, unused);
    }

    @Override public Void visitAnnotation(AnnotationTree tree, Void unused) {
        if (core && tree.getAnnotationType().toString().matches("(.+\\.)?Nullable")
                && !String.valueOf(trees.getElement(new TreePath(getCurrentPath(), tree.getAnnotationType())))
                    .equals("org.jspecify.annotations.Nullable")) fail("use JSpecify @Nullable");
        return super.visitAnnotation(tree, unused);
    }

    // Consult the old file only for candidate violations. An edit to the method ends its exemption.
    private boolean unchanged(Tree tree) {
        if (base.equals("-")) return false;
        try {
            Path previous = Path.of(base).resolve(file());
            if (!Files.isRegularFile(previous)) return false;
            String old = Files.readString(previous);
            var positions = trees.getSourcePositions();
            int start = (int) positions.getStartPosition(unit(), tree);
            int end = (int) positions.getEndPosition(unit(), tree);
            String declaration = unit().getSourceFile().getCharContent(false).subSequence(start, end).toString();
            return old.contains(declaration);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot compare " + file(), ex);
        }
    }

    private boolean overrides(ExecutableElement method, TypeElement owner) {
        for (TypeMirror parent : types.directSupertypes(owner.asType())) {
            for (Element member : elements.getAllMembers((TypeElement) types.asElement(parent))) {
                if (member instanceof ExecutableElement inherited && elements.overrides(method, inherited, owner)) return true;
            }
        }
        return false;
    }

    @Override public Void visitMethod(MethodTree tree, Void unused) {
        documentation();
        String name = tree.getName().toString();
        if (core && symbol() instanceof ExecutableElement method) {
            var owner = (TypeElement) method.getEnclosingElement();
            if (name.matches("(get|is)[A-Z].*") && method.getParameters().isEmpty() && !overrides(method, owner) && !unchanged(tree)) {
                fail("use bare accessor for " + name);
            }
            if (method.getModifiers().contains(Modifier.PUBLIC)) checkApi(owner.getSimpleName().toString(), method);
        }
        if (file().startsWith("demo/src/main") && name.equals("main") && tree.getParameters().size() == 1
                && tree.getModifiers().getFlags().containsAll(Set.of(Modifier.STATIC, Modifier.PUBLIC))
                && tree.getReturnType().toString().equals("void")
                && tree.getParameters().getFirst().getType().toString().matches("(java\\.lang\\.)?String\\[\\]")) {
            mains.add(treePathName());
        }
        return super.visitMethod(tree, unused);
    }

    private String treePathName() {
        var names = new ArrayDeque<String>();
        for (Tree tree : getCurrentPath()) if (tree instanceof ClassTree type) names.addFirst(type.getSimpleName().toString());
        return unit().getPackageName() + "." + String.join("$", names);
    }

    private static boolean scopeSetting(String name) {
        return INPUT_SETTINGS.contains(name) || Set.of("closeGrace", "cancelOn", "joinPolicy", "revokeBindingsOnClose").contains(name);
    }

    private void checkApi(String owner, ExecutableElement method) {
        String name = method.getSimpleName().toString();
        if (owner.equals("GroupValues") && Set.of("valueAt", "valueOf").contains(name)
                || owner.equals("TaskGroupResult") && Set.of("terminal", "terminalResult", "terminalValueOrThrow").contains(name)) {
            if (!nullable(method.getReturnType())) fail("preserve nullable result for " + method);
        }
        if (owner.equals("Par") && Set.of("map", "mapAndCombine", "raceK").contains(name)) fail("use the batch declaration stages");
        if (owner.equals("MappedBatch") && name.equals("combine")) {
            for (var parameter : method.getParameters()) {
                if (parameter.asType() instanceof DeclaredType combiner
                        && types.erasure(combiner).toString().equals(ROOT + ".Combiner")
                        && (combiner.getTypeArguments().isEmpty()
                        || !(combiner.getTypeArguments().getFirst() instanceof DeclaredType list)
                        || !types.erasure(list).toString().equals("java.util.List")
                        || list.getTypeArguments().size() != 1 || !nullable(list.getTypeArguments().getFirst()))) {
                    fail("combiner requires nullable list elements");
                }
            }
        }
        if (Set.of("TaskGroupResult", "TaskBatchResult", "BatchCombinedResult", "ImmediateResult").contains(owner)) {
            if (Set.of("cancel", "shutdown", "close", "shutdownNow", "interrupt").contains(name)) fail("result lifecycle method");
            var future = elements.getTypeElement("java.util.concurrent.Future");
            if (types.isSubtype(types.erasure(method.getReturnType()), types.erasure(future.asType()))
                    && !(owner.equals("ImmediateResult") && name.equals("asFuture"))) fail("result exposes a live future");
        }
        if (name.equals("rejectEnqueue") || name.equals("runOnCallerThread")) fail("executor owns admission");
        if (Set.of("TaskKey", "ScopeLocal").contains(owner) && Set.of("equals", "hashCode").contains(name)) fail("keys require object identity");
        if (owner.equals("TaskOptions") && !INPUT_SETTINGS.contains(name)
                && !Set.of("timeout", "inheritTimeout").contains(name)) fail("unexpected task option");
        if (owner.equals("ScopeStart") && !scopeSetting(name)) {
            fail("unexpected shared scope setting " + name);
        }
        if (owner.equals("BatchStart") && !Set.of("parallelism", "map").contains(name)
                || owner.equals("MappedBatch") && !Set.of("combine", "raceK", "runAll").contains(name)
                || owner.equals("CombinedBatch") && !name.equals("runAll")) fail("invalid batch stage " + name);
        if (owner.equals("GroupStart") && Set.of("parallelism", "combine", "combineValues").contains(name)
                || owner.equals("GroupStep") && (name.equals("parallelism") || scopeSetting(name))
                || owner.equals("CombinedGroupStep") && !name.equals("runAll")) fail("invalid group stage " + name);
        for (var param : method.getParameters()) {
            String type = types.erasure(param.asType()).toString();
            if (type.equals(ROOT + ".BatchOptions") && !(owner.equals("Par") && name.equals("batch"))
                    || type.equals(ROOT + ".TaskOptions") && !Set.of("par", "combine", "combineValues").contains(name)) {
                fail("wrong option role on " + method);
            }
        }
        if (owner.contains("Group") && method.getReturnType().toString().contains("TaskBatchResult<java.lang.Object>")) {
            fail("group cannot expose a homogeneous Object batch");
        }
    }

    private boolean subtype(TypeMirror type, String targetName) {
        TypeElement target = elements.getTypeElement(targetName);
        return target != null && types.isSubtype(types.erasure(type), types.erasure(target.asType()));
    }

    private boolean retainsWork(TypeMirror field) {
        return List.of("java.lang.Runnable", "java.util.concurrent.Callable", "java.util.concurrent.Future",
                "java.util.function.Supplier", "java.util.function.Consumer", "java.util.function.Function",
                ROOT + ".Combiner", ROOT + ".CancellationToken", ROOT + ".TaskExecutionContext",
                ROOT + ".MultiTaskContext", ROOT + ".ExecutionExitTracker", ROOT + ".ExecutionRecord")
                .stream().anyMatch(name -> subtype(field, name));
    }

    private boolean borrowedExecutor(ExpressionTree receiver) {
        Element binding = trees.getElement(TreePath.getPath(unit(), receiver));
        if (binding == null || !(binding.getKind().isField() || binding.getKind() == ElementKind.METHOD)) return false;
        String owner = binding.getEnclosingElement().toString();
        String name = binding.getSimpleName().toString();
        return owner.equals(ROOT + ".ExecutorRuntime")
                    && Set.of("suppliedExecutor", "introspectableExecutor", "submissionExecutor").contains(name)
                || owner.equals(ROOT + ".ExecutorIdentity") && name.equals("supplied")
                || owner.equals(ROOT + ".SlidingWindowSubmitter") && name.equals("pool");
    }

    private boolean phaseWait(ExecutableElement method, String name) {
        var owner = method.getEnclosingElement().asType();
        return switch (name) {
            case "get" -> subtype(owner, "java.util.concurrent.Future");
            case "await" -> subtype(owner, "java.util.concurrent.CountDownLatch")
                    || subtype(owner, "java.util.concurrent.CyclicBarrier")
                    || subtype(owner, "java.util.concurrent.locks.Condition");
            case "join" -> subtype(owner, "java.lang.Thread") || subtype(owner, "java.util.concurrent.CompletableFuture");
            case "isInterrupted", "interrupted", "sleep" -> subtype(owner, "java.lang.Thread");
            case "wait" -> method.getEnclosingElement().toString().equals("java.lang.Object");
            case "park", "parkNanos", "parkUntil" -> method.getEnclosingElement().toString().equals("java.util.concurrent.locks.LockSupport");
            default -> false;
        };
    }

    private static boolean nullable(TypeMirror type) {
        return type.getAnnotationMirrors().stream().anyMatch(a ->
                a.getAnnotationType().toString().equals("org.jspecify.annotations.Nullable"));
    }

    private String constant(ExpressionTree expression) {
        if (expression instanceof LiteralTree literal && literal.getValue() != null) return literal.getValue().toString();
        if (expression instanceof ParenthesizedTree parens) return constant(parens.getExpression());
        if (expression instanceof BinaryTree binary && binary.getKind() == Tree.Kind.PLUS) {
            String lhs = constant(binary.getLeftOperand());
            String rhs = constant(binary.getRightOperand());
            return lhs == null || rhs == null ? null : lhs + rhs;
        }
        if ((expression instanceof IdentifierTree || expression instanceof MemberSelectTree)
                && trees.getElement(TreePath.getPath(unit(), expression)) instanceof VariableElement field
                && field.getConstantValue() != null) return field.getConstantValue().toString();
        return null;
    }

    private void checkMessage(ExpressionTree arg, boolean template) {
        var type = trees.getTypeMirror(TreePath.getPath(unit(), arg));
        if (type == null || !types.erasure(type).toString().equals("java.lang.String")) return;
        String message = constant(arg);
        if (message == null || message.isEmpty()) return;
        var token = java.util.regex.Pattern.compile("[A-Za-z_$][\\w.$]*").matcher(message);
        boolean identifier = token.lookingAt() && (token.group().replaceFirst("\\.+$", "").matches(".+?[A-Z.$_0-9].*")
                || message.substring(token.end()).stripLeading().matches("(?s)['\"].*"));
        if (message.stripTrailing().endsWith(".") || Character.isUpperCase(message.charAt(0)) && !identifier) {
            fail("exception message must be a lowercase fragment");
        }
        if (template && message.replace("%s", "").contains("%")) fail("Guava templates accept only %s");
    }

    @Override public Void visitThrow(ThrowTree tree, Void unused) {
        if (core && tree.getExpression() instanceof NewClassTree created && !created.getArguments().isEmpty()
                && created.getIdentifier().toString().endsWith("Exception")) {
            checkMessage(created.getArguments().getFirst(), false);
        }
        return super.visitThrow(tree, unused);
    }

    private void checkLogging(Element element) {
        if (!(element instanceof TypeElement type)) return;
        String name = type.getQualifiedName().toString();
        if (name.startsWith("java.util.logging.") || name.startsWith("org.slf4j.") && !LOG_API.contains(name)) {
            fail("only classic SLF4J logging is supported: " + name);
        }
    }

    // Charge nested declarations to their outer owner. Par and ParRuntime also provide
    // shared services, so only their specific orchestration methods cross the boundary.
    private static String executionTarget(Element reference) {
        if (!(reference instanceof TypeElement || reference instanceof ExecutableElement
                || reference != null && reference.getKind().isField())) return null;
        // Synthetic members such as array.length have no top-level class.
        Element owner = reference;
        while (owner != null && !(owner.getEnclosingElement() instanceof PackageElement)) {
            owner = owner.getEnclosingElement();
        }
        if (!(owner instanceof TypeElement) || !owner.getEnclosingElement().toString().equals(ROOT)) return null;
        String target = owner.getSimpleName().toString();
        if (reference instanceof ExecutableElement && owner.equals(reference.getEnclosingElement())
                && (target.equals("Par") || target.equals("ParRuntime"))) {
            target += "." + reference.getSimpleName();
        }
        return target;
    }

    // Only a method declared directly on ParRuntime identifies a group entry point.
    // Keep its identity through lambdas and local classes inside the method.
    private String executionSource() {
        Tree child = null;
        for (TreePath path = getCurrentPath(); path != null; path = path.getParentPath()) {
            Tree tree = path.getLeaf();
            if (tree instanceof ClassTree type && path.getParentPath().getLeaf() instanceof CompilationUnitTree) {
                String owner = type.getSimpleName().toString();
                if (owner.equals("ParRuntime") && child instanceof MethodTree method) {
                    return owner + "." + method.getName();
                }
                return owner;
            }
            child = tree;
        }
        return "";
    }

    private void checkExecutionDependency(Element reference) {
        String target = executionTarget(reference);
        if (target == null) return;
        boolean batch = BATCH.contains(target) || BATCH_RESULTS.contains(target);
        boolean group = GROUP.contains(target) || GROUP_RESULTS.contains(target);
        if (!batch && !group) return;
        String source = executionSource();
        if ((PREPARATION.contains(source) && (BATCH.contains(target) || GROUP.contains(target)))
                || (batch && GROUP.contains(source))
                || (group && (source.equals("Par") || BATCH.contains(source)))) {
            fail("forbidden execution dependency " + source + " -> " + target);
        }
    }

    private void checkReference() {
        if (!core) return;
        Element reference = symbol();
        checkLogging(reference);
        checkExecutionDependency(reference);
    }

    @Override public Void visitMemberReference(MemberReferenceTree tree, Void unused) {
        if (core) checkExecutionDependency(symbol());
        return super.visitMemberReference(tree, unused);
    }

    @Override public Void visitIdentifier(IdentifierTree tree, Void unused) {
        checkReference();
        return super.visitIdentifier(tree, unused);
    }

    @Override public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
        checkReference();
        return super.visitMemberSelect(tree, unused);
    }

    private static List<? extends StatementTree> statements(Tree scope) {
        if (scope instanceof BlockTree block) return block.getStatements();
        if (scope instanceof CaseTree group) return group.getStatements();
        return null;
    }

    private static TreePath statementScope(TreePath statement) {
        var scope = statement.getParentPath();
        while (scope.getLeaf() instanceof LabeledStatementTree) scope = scope.getParentPath();
        return scope;
    }

    // The scanner visits statements in order, keeping switch groups independent.
    private void recordJoin() {
        var statement = getCurrentPath().getParentPath();
        if (!(statement.getLeaf() instanceof ExpressionStatementTree)) return;
        var scope = statementScope(statement);
        while (statements(scope.getLeaf()) != null) {
            joinEnclosingBlocks.add(scope.getLeaf());
            var parent = scope.getParentPath();
            if (!(parent.getLeaf() instanceof TryTree attempt) || attempt.getFinallyBlock() != scope.getLeaf()) return;
            scope = statementScope(parent);
        }
    }

    private void checkTestWait(MethodInvocationTree call, ExecutableElement method) {
        var name = method.getSimpleName();
        if (name.contentEquals("join") && method.getEnclosingElement().toString().equals("java.lang.Thread")) {
            recordJoin();
        } else if (name.contentEquals("get") && method.getParameters().isEmpty()
                && !method.getModifiers().contains(Modifier.STATIC)) {
            checkFutureRead(call, method);
        }
    }

    private TypeMirror implicitReceiver(ExecutableElement method) {
        // The nearest instance inheriting get() can implement Future even if its superclass does not.
        for (var path = getCurrentPath(); path != null; path = path.getParentPath()) {
            if (path.getLeaf() instanceof ClassTree && trees.getElement(path) instanceof TypeElement type
                    && elements.getAllMembers(type).contains(method)) return type.asType();
        }
        return method.getEnclosingElement().asType();
    }

    private static ExpressionTree unwrapped(ExpressionTree expression) {
        while (expression instanceof ParenthesizedTree parens) expression = parens.getExpression();
        return expression;
    }

    private TypeMirror receiverType(TreePath receiver, ExecutableElement method) {
        if (receiver == null) return implicitReceiver(method);
        // super and Outer.super select the parent implementation on the enclosing instance.
        if (receiver.getLeaf() instanceof IdentifierTree id && id.getName().contentEquals("super")
                || receiver.getLeaf() instanceof MemberSelectTree member && member.getIdentifier().contentEquals("super")) {
            return trees.getElement(receiver).getEnclosingElement().asType();
        }
        return trees.getTypeMirror(receiver);
    }

    private void checkFutureRead(MethodInvocationTree call, ExecutableElement method) {
        TreePath receiver = call.getMethodSelect() instanceof MemberSelectTree select
                ? new TreePath(new TreePath(getCurrentPath(), select), select.getExpression()) : null;
        TypeMirror type = receiverType(receiver, method);
        // Erasing the receiver would discard Future in a bound such as Runnable & Future<?>.
        var future = elements.getTypeElement("java.util.concurrent.Future").asType();
        if (!types.isSubtype(type, types.erasure(future))) return;
        Tree child = call;
        boolean innermost = true;
        for (Tree ancestor : getCurrentPath()) {
            if (ancestor instanceof LambdaExpressionTree || ancestor instanceof ClassTree || ancestor instanceof MethodTree) return;
            var group = statements(ancestor);
            if (group != null) {
                if (innermost) {
                    int index = statementIndex(group, child);
                    if (receiver != null && index > 0 && checksCompletion(group.get(index - 1), receiver)) return;
                    innermost = false;
                }
                if (joinEnclosingBlocks.contains(ancestor)) {
                    fail("unbounded Future.get() after Thread.join(): assert isDone() first, use Futures.getDone or a timed get");
                    return;
                }
            }
            child = ancestor;
        }
    }

    // Javac gives all declarators of a local declaration the same statement start.
    private int statementIndex(List<? extends StatementTree> group, Tree child) {
        int index = group.indexOf(child);
        if (child instanceof VariableTree) {
            var positions = trees.getSourcePositions();
            long start = positions.getStartPosition(unit(), child);
            while (index > 0 && group.get(index - 1) instanceof VariableTree previous
                    && positions.getStartPosition(unit(), previous) == start) index--;
        }
        return index;
    }

    private boolean checksCompletion(StatementTree previous, TreePath receiver) {
        while (previous instanceof LabeledStatementTree label) previous = label.getStatement();
        if (!(previous instanceof ExpressionStatementTree statement)
                || !(statement.getExpression() instanceof MethodInvocationTree assertion)) return false;
        Element target = trees.getElement(receiver);
        if (target == null || !Set.of(ElementKind.LOCAL_VARIABLE, ElementKind.RESOURCE_VARIABLE,
                ElementKind.PARAMETER, ElementKind.EXCEPTION_PARAMETER).contains(target.getKind())) return false;
        if (assertion.getMethodSelect() instanceof MemberSelectTree isTrue
                && isTrue.getIdentifier().contentEquals("isTrue") && assertion.getArguments().isEmpty()
                && unwrapped(isTrue.getExpression()) instanceof MethodInvocationTree factory
                && isAssertion(factory, "assertThat", "org.assertj.core.api.Assertions",
                        "org.assertj.core.api.AssertionsForClassTypes")) {
            return checksDone(factory, target);
        }
        return isAssertion(assertion, "assertTrue", "org.junit.jupiter.api.Assertions") && checksDone(assertion, target);
    }

    private boolean isAssertion(MethodInvocationTree call, String name, String... owners) {
        return trees.getElement(TreePath.getPath(unit(), call)) instanceof ExecutableElement method
                && method.getSimpleName().contentEquals(name)
                && List.of(owners).contains(method.getEnclosingElement().toString());
    }

    private boolean checksDone(MethodInvocationTree assertion, Element target) {
        return !assertion.getArguments().isEmpty()
                && unwrapped(assertion.getArguments().getFirst()) instanceof MethodInvocationTree done
                && done.getArguments().isEmpty() && done.getMethodSelect() instanceof MemberSelectTree select
                && select.getIdentifier().contentEquals("isDone")
                && target.equals(trees.getElement(TreePath.getPath(unit(), select.getExpression())));
    }

    @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
        if (core && symbol() instanceof ExecutableElement called) {
            String owner = called.getEnclosingElement().toString();
            String name = called.getSimpleName().toString();
            if (owner.equals("java.util.Objects") && name.equals("requireNonNull") && !unchanged(tree)) {
                fail("replace Objects.requireNonNull with Guava checkNotNull");
            }
            if (owner.equals("com.google.common.base.Preconditions") || owner.equals("com.google.common.base.Verify")) {
                int position = switch (name) {
                    case "checkElementIndex", "checkPositionIndex" -> 2;
                    case "checkState", "checkArgument", "checkNotNull", "verify", "verifyNotNull" -> 1;
                    default -> -1;
                };
                if (position >= 0 && position < tree.getArguments().size()) {
                    checkMessage(tree.getArguments().get(position), position == 1 && called.getParameters().size() > 2);
                }
            }
            if (owner.equals("org.slf4j.LoggerFactory") && name.equals("getLogger")) {
                TypeElement enclosing = trees.getScope(getCurrentPath()).getEnclosingClass();
                var arg = tree.getArguments().getFirst();
                if (!(arg instanceof MemberSelectTree literal) || !literal.getIdentifier().contentEquals("class")
                        || !enclosing.equals(trees.getElement(TreePath.getPath(unit(), literal.getExpression())))
                        || !loggers.add(enclosing)) fail("expected one LoggerFactory.getLogger(Owner.class)");
            } else if (owner.startsWith("org.slf4j.") && (!owner.equals(LOGGER)
                    || !name.matches("(trace|debug|info|warn|error|is(Trace|Debug|Info|Warn|Error)Enabled|getName)")
                    || called.getParameters().stream().anyMatch(p -> p.asType().toString().equals("org.slf4j.Marker")))) {
                fail("only classic SLF4J methods are permitted");
            }
            if ((name.equals("shutdown") || name.equals("shutdownNow"))
                    && tree.getMethodSelect() instanceof MemberSelectTree select
                    && subtype(called.getEnclosingElement().asType(), "java.util.concurrent.ExecutorService")
                    && borrowedExecutor(select.getExpression())) fail("do not shut down a borrowed executor");
            if (enclosingMethod().equals("phase") && treePathName().endsWith(".ExecutionPhaseHintFuture")
                    && phaseWait(called, name)) {
                fail("phase must not inspect interruption or wait");
            }
        } else if (!core && file().toString().endsWith("LincheckTest.java")
                && tree.getMethodSelect().toString().endsWith("runConcurrentTest")
                && (tree.getArguments().size() < 3 || !tree.getArguments().get(0).toString().equals("LincheckModels.INVOCATIONS")
                || !tree.getArguments().get(1).toString().startsWith("LincheckModels."))) {
            fail("use shared LincheckModels settings");
        }
        // Evaluate the receiver and arguments before recording the effect of a join.
        super.visitMethodInvocation(tree, unused);
        if (coreTest && symbol() instanceof ExecutableElement method) checkTestWait(tree, method);
        return null;
    }

    private String enclosingMethod() {
        for (Tree t : getCurrentPath()) if (t instanceof MethodTree m) return m.getName().toString();
        return "";
    }

    @Override public Void visitNewClass(NewClassTree tree, Void unused) {
        if (!core && file().toString().endsWith("LincheckTest.java")
                && tree.getIdentifier().toString().matches("(.+\\.)?LincheckSettings")) {
            fail("construct settings only in LincheckModels");
        }
        return super.visitNewClass(tree, unused);
    }

    private void checkDemoScript() throws IOException {
        var listed = new TreeSet<String>();
        var command = java.util.regex.Pattern.compile("(?:^|[\\s;])['\"]?-Dexec\\.mainClass=['\"]?([\\w.$]+)['\"]?(?=[\\s;]|$)");
        for (String line : Files.readAllLines(root.resolve("demo/scripts/run-demos.sh"))) {
            var match = command.matcher(line.split("#", 2)[0]);
            while (match.find()) listed.add(match.group(1));
        }
        for (String main : listed) {
            if (!mains.contains(main)) {
                System.err.println("demo/scripts/run-demos.sh: unknown " + main);
                failures++;
            }
        }
        for (String main : mains) {
            if (!listed.contains(main)) {
                System.err.println("demo/scripts/run-demos.sh: missing " + main);
                failures++;
            }
        }
    }

    private static int inspect(Path root, List<Path> sources, String cp, Sources source, boolean preview, String base)
            throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            var options = new ArrayList<>(List.of("-proc:none", "-classpath", cp, "-Xlint:none"));
            if (source == Sources.CORE_TEST) options.addAll(List.of("--release", "11"));
            var task = (JavacTask) compiler.getTask(null, files, diagnostics,
                    options, null, files.getJavaFileObjectsFromPaths(sources));
            var units = task.parse();
            if (source != Sources.OTHER) task.analyze();
            for (var diagnostic : diagnostics.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                    throw new IOException("cannot inspect sources: " + diagnostic);
                }
            }
            var scan = new CheckJavaPolicy(task, root, source, preview, base);
            for (var unit : units) scan.scan(unit, null);
            if (source == Sources.OTHER && Files.isDirectory(root.resolve("demo/src/main/java"))) scan.checkDemoScript();
            return scan.failures;
        }
    }

    // Compare compiler trees, including bodies, so a comment edit cannot trigger a
    // code-only route and an edit inside an existing synchronized block can.
    private static class RouteScanner extends TreePathScanner<Void, Void> {
        final List<String> primitives = new ArrayList<>();
        final List<String> assertions = new ArrayList<>();

        private String scoped(Tree tree) {
            var scope = new ArrayDeque<String>();
            Tree child = null;
            for (Tree parent : getCurrentPath()) {
                if (parent instanceof ClassTree type) scope.addFirst(type.getSimpleName().toString());
                if (parent instanceof MethodTree method) scope.addFirst(method.getName() + "(" + method.getParameters() + ")");
                if (parent instanceof IfTree branch) {
                    scope.addFirst("if " + branch.getCondition()
                            + (branch.getElseStatement() == child ? " else" : branch.getThenStatement() == child ? " then" : " condition"));
                }
                if (parent instanceof ConditionalExpressionTree choice) {
                    scope.addFirst(choice.getCondition() + (choice.getTrueExpression() == child ? " true" : " false"));
                }
                if (parent instanceof SwitchTree statement) scope.addFirst("switch " + statement.getExpression());
                if (parent instanceof SwitchExpressionTree expression) scope.addFirst("switch " + expression.getExpression());
                if (parent instanceof CaseTree arm) scope.addFirst("case " + arm.getLabels());
                if (parent instanceof CatchTree handler) scope.addFirst("catch " + handler.getParameter());
                if (parent instanceof TryTree attempt) scope.addFirst(attempt.getFinallyBlock() == child ? "finally" : "try");
                if (parent instanceof WhileLoopTree loop) scope.addFirst("while " + loop.getCondition());
                if (parent instanceof DoWhileLoopTree loop) scope.addFirst("do while " + loop.getCondition());
                if (parent instanceof ForLoopTree loop) scope.addFirst("for " + loop.getCondition());
                if (parent instanceof EnhancedForLoopTree loop) scope.addFirst("for each " + loop.getExpression());
                child = parent;
            }
            return scope + tree.toString();
        }

        @Override public Void visitAssert(AssertTree tree, Void p) {
            assertions.add(scoped(tree));
            return super.visitAssert(tree, p);
        }

        private String assertion() {
            TreePath path = getCurrentPath();
            while (path.getParentPath() != null && path.getParentPath().getLeaf() instanceof MemberSelectTree select
                    && select.getExpression() == path.getLeaf()
                    && path.getParentPath().getParentPath().getLeaf() instanceof MethodInvocationTree call
                    && call.getMethodSelect() == select) {
                path = path.getParentPath().getParentPath();
            }
            return scoped(path.getLeaf());
        }

        @Override public Void visitSynchronized(SynchronizedTree tree, Void p) {
            primitives.add(scoped(tree));
            return super.visitSynchronized(tree, p);
        }

        @Override public Void visitMethod(MethodTree tree, Void p) {
            if (tree.getModifiers().getFlags().contains(Modifier.SYNCHRONIZED)) primitives.add(scoped(tree));
            return super.visitMethod(tree, p);
        }

        @Override public Void visitMemberReference(MemberReferenceTree tree, Void p) {
            if (tree.getName().contentEquals("interrupt")) primitives.add(scoped(tree));
            return super.visitMemberReference(tree, p);
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void p) {
            String name = tree.getMethodSelect() instanceof MemberSelectTree select
                    ? select.getIdentifier().toString() : tree.getMethodSelect().toString();
            if (name.equals("interrupt") && tree.getArguments().isEmpty()) primitives.add(scoped(tree));
            if (name.matches("assert.*|fail|verify")) assertions.add(assertion());
            return super.visitMethodInvocation(tree, p);
        }
    }

    // A compilation unit's pretty-printer preserves Javadoc. Printing its individual
    // declarations drops documentation without interpreting comment-like strings.
    private static List<String> declarations(CompilationUnitTree unit) {
        var result = new ArrayList<String>();
        result.add(String.valueOf(unit.getPackage()));
        result.add(String.valueOf(unit.getModule()));
        unit.getImports().forEach(t -> result.add(t.toString()));
        unit.getTypeDecls().forEach(t -> result.add(t.toString()));
        return result;
    }

    private static Set<String> publicSurface(CompilationUnitTree unit) {
        var signatures = new TreeSet<String>();
        for (Tree top : unit.getTypeDecls()) {
            if (top instanceof ClassTree type && type.getModifiers().getFlags().contains(Modifier.PUBLIC)) {
                addSignatures(signatures, String.valueOf(unit.getPackageName()), type);
            }
        }
        return signatures;
    }

    private static void addSignatures(Set<String> signatures, String prefix, ClassTree type) {
        String owner = prefix + "." + type.getSimpleName();
        signatures.add(Arrays.asList(owner, type.getKind(), type.getModifiers(), type.getTypeParameters(),
                type.getExtendsClause(), type.getImplementsClause(), type.getPermitsClause()).toString());
        for (Tree member : type.getMembers()) {
            var modifiers = switch (member) {
                case ClassTree nested -> nested.getModifiers();
                case MethodTree method -> method.getModifiers();
                case VariableTree field -> field.getModifiers();
                default -> null;
            };
            if (modifiers == null || modifiers.getFlags().contains(Modifier.PRIVATE)) continue;
            if (type.getKind() != Tree.Kind.INTERFACE && type.getKind() != Tree.Kind.ANNOTATION_TYPE && Collections.disjoint(modifiers.getFlags(),
                    Set.of(Modifier.PUBLIC, Modifier.PROTECTED))) continue;
            if (member instanceof ClassTree nested) {
                addSignatures(signatures, owner, nested);
            } else if (member instanceof MethodTree method) {
                var parameters = method.getParameters().stream().map(p -> Arrays.asList(
                        p.getModifiers().getAnnotations(), p.getType(), p.toString().contains("..."))).toList();
                signatures.add(Arrays.asList(owner, modifiers, method.getName(), method.getTypeParameters(),
                        method.getReturnType(), parameters, method.getThrows(), method.getDefaultValue()).toString());
            } else if (member instanceof VariableTree field) {
                signatures.add(Arrays.asList(owner, modifiers, field.getName(), field.getType()).toString());
            }
        }
    }

    private static String routeFlags(CompilationUnitTree old, CompilationUnitTree now) {
        var left = new RouteScanner();
        var right = new RouteScanner();
        left.scan(old, null);
        right.scan(now, null);
        var flags = new ArrayList<String>();
        if (!left.primitives.equals(right.primitives)) flags.add("primitive");
        if (!left.assertions.equals(right.assertions)) flags.add("assertions");
        if (!declarations(old).equals(declarations(now))) flags.add("code");
        if (!publicSurface(old).equals(publicSurface(now))) flags.add("api");
        return String.join(",", flags);
    }

    private static void routes(String[] args) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var log = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(log, Locale.ROOT, StandardCharsets.UTF_8)) {
            var sources = files.getJavaFileObjects(Arrays.copyOfRange(args, 1, args.length));
            var task = (JavacTask) compiler.getTask(null, files, log, List.of("-proc:none"), null, sources);
            var iter = task.parse().iterator();
            while (iter.hasNext()) {
                var old = iter.next();
                var now = iter.next();
                System.out.println(routeFlags(old, now));
            }
            if (log.getDiagnostics().stream().anyMatch(d -> d.getKind() == Diagnostic.Kind.ERROR)) {
                throw new IOException("could not parse Java route inputs");
            }
        }
    }

    public static void main(String[] args) throws IOException {
        if (args[0].equals("--routes")) {
            routes(args);
            return;
        }
        Path root = Path.of(args[0]).toAbsolutePath().normalize();
        var production = new ArrayList<Path>();
        var tests = new ArrayList<Path>();
        var others = new ArrayList<Path>();
        for (String module : List.of("core", "demo", "integrations", "verification/maven-central-consumer")) {
            for (String kind : List.of("main", "test")) {
                Path source = root.resolve(module + "/src/" + kind + "/java");
                if (!Files.isDirectory(source)) continue;
                try (var paths = Files.walk(source)) {
                    var target = !module.equals("core") ? others : kind.equals("main") ? production : tests;
                    paths.filter(p -> p.toString().endsWith(".java")).sorted().forEach(target::add);
                }
            }
        }
        if (!production.contains(root.resolve("core/src/main/java/" + ROOT.replace('.', '/') + "/package-info.java"))) {
            throw new IOException("missing package-info.java for " + ROOT);
        }
        boolean preview = args[2].startsWith("0.");
        String cp = Files.readString(Path.of(args[1])).strip();
        int failures = inspect(root, production, cp, Sources.LIBRARY, preview, args[3]);
        if (!tests.isEmpty()) {
            String testCp = root.resolve("core/target/classes") + java.io.File.pathSeparator + cp;
            failures += inspect(root, tests, testCp, Sources.CORE_TEST, preview, args[3]);
        }
        if (!others.isEmpty()) failures += inspect(root, others, "", Sources.OTHER, preview, args[3]);
        if (failures > 0) System.exit(1);
        System.out.println("Java policy: OK");
    }
}
