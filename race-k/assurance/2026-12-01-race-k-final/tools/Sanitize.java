import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.expr.*;
import java.nio.file.*;
import java.util.*;

/** Keeps public/protected API with Javadoc; replaces bodies with throw; drops private and package-private members. */
public class Sanitize {
    public static void main(String[] args) throws Exception {
        StaticJavaParser.getParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17);
        Path src = Paths.get(args[0]), out = Paths.get(args[1]);
        try (var files = Files.list(src)) {
            for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".java"))::iterator) {
                CompilationUnit cu = StaticJavaParser.parse(f);
                boolean keep = false;
                for (TypeDeclaration<?> t : new ArrayList<>(cu.getTypes())) {
                    if (t.isPublic()) { strip(t); keep = true; } else t.remove();
                }
                if (keep) Files.writeString(out.resolve(f.getFileName()), cu.toString());
            }
        }
    }
    static boolean visible(BodyDeclaration<?> m, boolean inInterface) {
        if (inInterface) return true;
        if (m instanceof NodeWithModifiers<?> n) return n.hasModifier(Modifier.Keyword.PUBLIC) || n.hasModifier(Modifier.Keyword.PROTECTED);
        return false;
    }
    static void strip(TypeDeclaration<?> t) {
        boolean iface = t instanceof ClassOrInterfaceDeclaration c && c.isInterface();
        for (BodyDeclaration<?> m : new ArrayList<>(t.getMembers())) {
            if (m instanceof EnumConstantDeclaration) continue;
            if (m instanceof TypeDeclaration<?> nested) {
                if (visible(m, iface) || nested.isPublic()) strip(nested); else m.remove();
                continue;
            }
            if (m instanceof InitializerDeclaration) { m.remove(); continue; }
            if (!visible(m, iface)) { m.remove(); continue; }
            if (m instanceof FieldDeclaration fd) {
                if (!fd.isStatic() || !fd.isFinal()) { m.remove(); continue; }
                for (var v : fd.getVariables()) v.removeInitializer();
                fd.getModifiers().removeIf(x -> x.getKeyword() == Modifier.Keyword.FINAL);
                continue;
            }
            if (m instanceof MethodDeclaration md && md.getBody().isPresent()) md.setBody(stub());
            if (m instanceof ConstructorDeclaration cd) cd.setBody(stub());
        }
        if (t instanceof EnumDeclaration e) {
            for (var c : e.getEntries()) { c.getArguments().clear(); c.getClassBody().clear(); }
        }
    }
    static BlockStmt stub() {
        return new BlockStmt().addStatement(new ThrowStmt(new ObjectCreationExpr(null,
            StaticJavaParser.parseClassOrInterfaceType("UnsupportedOperationException"),
            new NodeList<>(new StringLiteralExpr("sanitized API view")))));
    }
}
