import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;
import javax.lang.model.element.*;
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
    private boolean testSource;

    private ReportOrphans(JavacTask task) {
        trees = Trees.instance(task);
        types = task.getTypes();
        elements = task.getElements();
    }

    private void edge(Element from, Element to) {
        if (testSource) tests.add(to);
        else if (from != null) edges.computeIfAbsent(from, ignored -> new HashSet<>()).add(to);
    }

    private static boolean exposed(Element symbol) {
        var flags = symbol.getModifiers();
        return flags.contains(Modifier.PUBLIC) || flags.contains(Modifier.PROTECTED);
    }

    private boolean overrides(Element symbol, TypeElement owner) {
        if (!(symbol instanceof ExecutableElement method) || method.getModifiers().contains(Modifier.STATIC)
                || method.getModifiers().contains(Modifier.PRIVATE)) return false;
        for (var parent : types.directSupertypes(owner.asType())) {
            for (var member : elements.getAllMembers((TypeElement) types.asElement(parent))) {
                if (member instanceof ExecutableElement inherited && inherited.getKind() == ElementKind.METHOD
                        && elements.overrides(method, inherited, owner)) return true;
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
        Element method = trees.getElement(getCurrentPath());
        // Initializers, constructors and local classes share their enclosing node.
        if (testSource || method.getKind() != ElementKind.METHOD
                || !declarations.containsKey(method.getEnclosingElement())) {
            return super.visitMethod(tree, caller);
        }
        declare(method);
        return super.visitMethod(tree, method);
    }

    private void reference(Element caller) {
        Element target = trees.getElement(getCurrentPath());
        if (target == null) return;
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

    private record Finding(String location, boolean production, boolean tested) {}

    private Map<String, Finding> snapshot() {
        var production = reachable(api);
        var tested = reachable(tests);
        var result = new TreeMap<String, Finding>();
        declarations.forEach((symbol, location) -> result.put(key(symbol),
                new Finding(location, production.contains(symbol), tested.contains(symbol))));
        return result;
    }

    private static Map<String, Finding> scan(Path root, String cp, boolean includeTests) throws IOException {
        var main = root.resolve("src/main/java");
        var test = root.resolve("src/test/java");
        var sources = new ArrayList<Path>();
        for (var dir : includeTests && Files.isDirectory(test) ? List.of(main, test) : List.of(main)) {
            try (var paths = Files.walk(dir)) {
                paths.filter(p -> p.toString().endsWith(".java")).sorted().forEach(sources::add);
            }
            if (sources.isEmpty()) throw new IOException("no Java sources under " + dir);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var log = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(log, Locale.ROOT, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, files, log,
                    List.of("-proc:none", "-classpath", cp, "--release", "11"),
                    null, files.getJavaFileObjectsFromPaths(sources));
            var units = task.parse();
            task.analyze();
            for (var diagnostic : log.getDiagnostics()) {
                if (diagnostic.getKind() == Diagnostic.Kind.ERROR) throw new IOException(diagnostic.toString());
            }
            var graph = new ReportOrphans(task);
            for (var unit : units) {
                graph.testSource = Path.of(unit.getSourceFile().toUri()).startsWith(test.toAbsolutePath().normalize());
                graph.scan(unit, null);
            }
            return graph.snapshot();
        }
    }

    public static void main(String[] args) throws IOException {
        String cp = Files.readString(Path.of(args[1])).strip();
        var head = scan(Path.of(args[0]), cp, true);
        Map<String, Finding> base = args.length > 2 ? scan(Path.of(args[2]), cp, false) : Map.of();
        System.out.println("Orphan candidates (advisory) for " + args[0]);
        head.forEach((key, finding) -> {
            if (finding.production()) return;
            var previous = base.get(key);
            if (previous != null && !previous.production()) return;
            String change = args.length == 2 ? "inventory"
                    : previous == null ? "new declaration" : "lost production path";
            System.out.printf("%s [%s, %s] %s%n", finding.location(), change,
                    finding.tested() ? "test-only" : "unreferenced", key);
        });
    }
}
