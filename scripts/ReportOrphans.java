import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import javax.lang.model.element.*;
import javax.lang.model.type.*;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.*;

/** Compare resolved Java source graphs without running code or annotation processors. */
final class ReportOrphans extends TreePathScanner<Void, Element> {
    private final Trees trees;
    private final Types types;
    private final Elements elements;
    private final Map<Element, Set<Element>> edges = new HashMap<>();
    private final Map<Element, String> declarations = new HashMap<>();
    private final Set<Element> api = new HashSet<>();
    private final Set<Element> tests = new HashSet<>();
    private final boolean testSource;
    private final Set<String> testReferences = new HashSet<>();

    private ReportOrphans(JavacTask task, boolean testSource) {
        this.testSource = testSource;
        trees = Trees.instance(task);
        types = task.getTypes();
        elements = task.getElements();
    }

    private void edge(Element from, Element to) {
        if (testSource) {
            // A test source can shadow a production class with the same binary name.
            // Compiler-generated methods such as enum values() have only an owner path.
            Element owner = to instanceof TypeElement ? to : to.getEnclosingElement();
            if (trees.getPath(owner) == null) testReferences.add(key(to));
            return;
        }
        if (from == null) api.add(to); // Package annotations have no enclosing type.
        else edges.computeIfAbsent(from, ignored -> new HashSet<>()).add(to);
    }

    private static boolean exposed(Element symbol) {
        var flags = symbol.getModifiers();
        return flags.contains(Modifier.PUBLIC) || flags.contains(Modifier.PROTECTED);
    }

    private boolean overrides(Element symbol, TypeElement owner) {
        if (!(symbol instanceof ExecutableElement method) || method.getModifiers().contains(Modifier.STATIC)
                || method.getModifiers().contains(Modifier.PRIVATE)) return false;
        var pending = new ArrayDeque<TypeMirror>(types.directSupertypes(owner.asType()));
        var seen = new HashSet<Element>();
        while (!pending.isEmpty()) {
            var parent = (TypeElement) types.asElement(pending.remove());
            if (!seen.add(parent)) continue;
            pending.addAll(types.directSupertypes(parent.asType()));
            for (var member : parent.getEnclosedElements()) {
                if (!(member instanceof ExecutableElement inherited) || inherited.getKind() != ElementKind.METHOD
                        || !method.getSimpleName().equals(inherited.getSimpleName())) continue;
                if (elements.overrides(method, inherited, owner)) return true;
                // An intervening class in another package can hide a package-private ancestor
                // from getAllMembers and overrides, even when dispatch returns to its package.
                if (!inherited.getModifiers().contains(Modifier.PRIVATE)
                        && !inherited.getModifiers().contains(Modifier.STATIC)
                        && elements.getPackageOf(parent).equals(elements.getPackageOf(owner))
                        && types.isSubsignature((ExecutableType) method.asType(),
                                (ExecutableType) types.asMemberOf((DeclaredType) owner.asType(), inherited))) return true;
            }
        }
        return false;
    }

    private void declare(Element symbol) {
        var unit = getCurrentPath().getCompilationUnit();
        long start = trees.getSourcePositions().getStartPosition(unit, getCurrentPath().getLeaf());
        declarations.put(symbol, unit.getSourceFile().getName() + ":" + unit.getLineMap().getLineNumber(start));
        Element owner = symbol.getEnclosingElement();
        if (owner instanceof TypeElement type) {
            edge(symbol, owner);
            // Account for callbacks and inherited implementations even without a direct call.
            if (exposed(symbol) || overrides(symbol, type)) edge(owner, symbol);
        } else if (exposed(symbol)) {
            api.add(symbol);
        }
    }

    @Override public Void visitClass(ClassTree tree, Element caller) {
        var type = (TypeElement) trees.getElement(getCurrentPath());
        boolean namedMember = type.getNestingKind() == NestingKind.MEMBER
                && declarations.containsKey(type.getEnclosingElement());
        if (testSource || type.getNestingKind() != NestingKind.TOP_LEVEL && !namedMember) {
            return super.visitClass(tree, caller);
        }
        declare(type);
        return super.visitClass(tree, type);
    }

    @Override public Void visitMethod(MethodTree tree, Element caller) {
        var method = (ExecutableElement) trees.getElement(getCurrentPath());
        // Initializers, constructors and local classes share their enclosing node.
        if (testSource || method.getKind() != ElementKind.METHOD
                || !declarations.containsKey(method.getEnclosingElement())) {
            return super.visitMethod(tree, caller);
        }
        declare(method);
        if (method.getSimpleName().contentEquals("main") && method.getModifiers().containsAll(
                Set.of(Modifier.PUBLIC, Modifier.STATIC)) && method.getReturnType().getKind() == TypeKind.VOID && key(method).endsWith("#main(java.lang.String[])")) {
            api.add(method);
        }
        return super.visitMethod(tree, method);
    }

    private void reference(Element caller) {
        Element target = trees.getElement(getCurrentPath());
        if (target == null) return;
        // An inherited static import can be the only reference to the importing facade.
        if (getCurrentPath().getLeaf() instanceof IdentifierTree && target.getModifiers().contains(Modifier.STATIC)
                && target.getEnclosingElement() instanceof TypeElement owner) {
            for (var entry : getCurrentPath().getCompilationUnit().getImports()) {
                if (!entry.isStatic() || !(entry.getQualifiedIdentifier() instanceof MemberSelectTree select)) continue;
                var name = select.getIdentifier();
                if (!name.contentEquals("*") && !name.equals(target.getSimpleName())) continue;
                var facade = elements.getTypeElement(select.getExpression().toString());
                if (facade != null && !owner.equals(facade)
                        && types.isSubtype(types.erasure(facade.asType()), types.erasure(owner.asType()))) {
                    edge(caller, facade);
                }
            }
        }
        if (target instanceof TypeElement || target.getKind() == ElementKind.METHOD) {
            edge(caller, target);
        } else if (target.getKind().isField() || target.getKind() == ElementKind.CONSTRUCTOR) {
            edge(caller, target.getEnclosingElement());
        }
    }

    @Override public Void visitIdentifier(IdentifierTree tree, Element caller) {
        reference(caller);
        return super.visitIdentifier(tree, caller);
    }

    @Override public Void visitMemberSelect(MemberSelectTree tree, Element caller) {
        reference(caller);
        return super.visitMemberSelect(tree, caller);
    }

    @Override public Void visitMemberReference(MemberReferenceTree tree, Element caller) {
        reference(caller);
        return super.visitMemberReference(tree, caller);
    }

    @Override public Void visitImport(ImportTree tree, Element caller) {
        return null;
    }

    private Set<Element> reachable(Set<Element> roots) {
        var visited = new HashSet<Element>();
        var queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty()) {
            Element next = queue.remove();
            if (visited.add(next)) queue.addAll(edges.getOrDefault(next, Set.of()));
        }
        return visited;
    }

    private String key(Element symbol) {
        if (symbol instanceof TypeElement type) return type.getQualifiedName().toString();
        var method = (ExecutableElement) symbol;
        return method.getEnclosingElement() + "#" + method.getSimpleName() + method.getParameters().stream()
                .map(p -> types.erasure(p.asType()).toString()).collect(Collectors.joining(",", "(", ")"));
    }

    private static String declaredAccess(Element symbol) {
        var flags = symbol.getModifiers();
        if (flags.contains(Modifier.PUBLIC)) return "public";
        if (flags.contains(Modifier.PROTECTED)) return "protected";
        if (flags.contains(Modifier.PRIVATE)) return "private";
        return "package-private";
    }

    private record Finding(String location, String access, boolean production, boolean tested) {}

    private Map<String, Finding> snapshot(Set<String> references) {
        references.stream().map(symbols::get).filter(Objects::nonNull).forEach(tests::add);
        var production = reachable(api);
        var tested = reachable(tests);
        var result = new TreeMap<String, Finding>();
        symbols.forEach((name, symbol) -> result.put(name,
                new Finding(declarations.get(symbol), declaredAccess(symbol),
                        production.contains(symbol), tested.contains(symbol))));
        return result;
    }

    private static ReportOrphans analyze(Path source, String cp, Path output, boolean test) throws IOException {
        List<Path> sources;
        try (var paths = Files.walk(source)) {
            sources = paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        if (sources.isEmpty()) throw new IOException("no Java sources under " + source);
        var compiler = ToolProvider.getSystemJavaCompiler();
        var log = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(log, Locale.ROOT, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, log,
                    List.of("-proc:none", "-classpath", cp, "--release", test ? "11" : "8", "-d", output.toString()),
                    null, files.getJavaFileObjectsFromPaths(sources));
            var units = task.parse();
            task.analyze();
            checkErrors(log);
            var graph = new ReportOrphans(task, test);
            for (var unit : units) graph.scan(unit, null);
            if (!test) {
                graph.declarations.keySet().forEach(symbol -> graph.symbols.put(graph.key(symbol), symbol));
                task.generate();
                checkErrors(log);
            }
            return graph;
        }
    }

    private static void checkErrors(DiagnosticCollector<JavaFileObject> log) throws IOException {
        for (var diagnostic : log.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) throw new IOException(diagnostic.toString());
        }
    }

    // Source and class-file elements belong to distinct javac tasks. Join by erased signature.
    private final Map<String, Element> symbols = new HashMap<>();

    private static Map<String, Finding> scan(Path root, String cp, Path output, boolean includeTests) throws IOException {
        var graph = analyze(root.resolve("src/main/java"), cp, output, false);
        var test = root.resolve("src/test/java");
        Set<String> references = includeTests && Files.isDirectory(test)
                ? analyze(test, output + File.pathSeparator + cp, output, true).testReferences : Set.of();
        return graph.snapshot(references);
    }

    private static String priorClasspath(String cp, String priorCore) throws IOException {
        String[] entries = cp.split(File.pathSeparator);
        boolean replaced = false;
        for (int i = 0; i < entries.length; i++) {
            Path path = Path.of(entries[i]).toAbsolutePath();
            if (path.getNameCount() >= 6 && path.getParent().getParent().endsWith("io/github/monadrome/parallel-in-scope")) {
                entries[i] = priorCore;
                replaced = true;
            }
        }
        if (!replaced) throw new IOException("missing core artifact on consumer classpath");
        return String.join(File.pathSeparator, entries);
    }

    public static void main(String[] args) throws IOException {
        Path classpath = Path.of(args[1]).toAbsolutePath();
        Path work = classpath.getParent();
        String cp = Files.readString(classpath).strip();
        var head = scan(Path.of(args[0]), cp, Files.createTempDirectory(work, "classes"), true);
        Map<String, Finding> base = args.length > 2
                ? scan(Path.of(args[2]), args.length > 3 ? priorClasspath(cp, args[3]) : cp,
                        Files.createTempDirectory(work, "previous"), false) : Map.of();
        System.out.println("Orphan candidates (advisory) for " + args[0]);
        System.out.println("Reachability covers this module only. External usage is unknown.");
        head.forEach((key, finding) -> {
            if (finding.production()) return;
            var previous = base.get(key);
            if (previous != null && !previous.production()) return;
            String change = args.length == 2 ? "inventory"
                    : previous == null ? "new declaration" : "lost production path";
            System.out.printf("%s [declared %s] [%s, %s] %s%n", finding.location(), finding.access(), change,
                    finding.tested() ? "test-only" : "unreferenced", key);
        });
    }
}
