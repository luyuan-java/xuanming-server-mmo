package com.game.pbmysql.testing;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * 从源码里取出每一条 SQL（只给单测用：读源码，不编译、不连库）。{@link PartitionedStatements} 与 {@code SqlReadBoundsAndRowLocksTest} 共用。
 *
 * <p>仓库里的写法都认：
 * <ul>
 *   <li>字面量与 {@code +} 拼接。常量（本文件的或「类名.常量」）与局部变量按声明时的值代入，三元表达式两支都填进去，求不出的项换成一个空格；</li>
 *   <li>方法里引用别处写好的一条（{@link #CONSTANT}）；</li>
 *   <li>MyBatis 注解里的字符串数组，用空格连成一条；</li>
 *   <li>{@code PbMysql} 按行类的读和写，以及各存储自己包的 {@code list(连接, XxxRow.class, "条件", …)}：补上表名。</li>
 * </ul>
 * 认不出的：整段由参数传进来的语句、行类由泛型参数传进来的读写。
 */
final class SourceSql extends TreeScanner<Void, Void> {

    /** 一个文件里的一个方法（构造器是 {@code <init>}）；写在字段初值里的是字段。 */
    record Member(String file, String name) {
    }

    /** @param via 空串 = 源码里就写在这个位置；{@link #CONSTANT} = 引用别处写好的一条；其余是补出它的那个方法的名字 */
    record Statement(Member in, long line, String text, String via) {

        String position() {
            return in.file() + ":" + line;
        }
    }

    /** 一次方法调用。{@code receiver}：没写是空串，变量、字段与 {@code this} 是原文，别的表达式是 "?"。 */
    record Call(Member in, long line, String receiver, String name) {
    }

    static final String CONSTANT = "constant";

    /** 常量互相引用的层数上限：正常代码两三层，防同名变量互指时转不出来。 */
    private static final int MAX_DEPTH = 16;
    static final Pattern STATEMENT_HEAD = Pattern.compile("\\W*(?:SELECT|INSERT|UPDATE|DELETE|REPLACE|WITH|FROM)\\b");
    private static final Pattern WORD = Pattern.compile("\\w+");
    /** {@code PbMysql} 里第二个参数就是行的方法 → 补成的语句。 */
    private static final Map<String, String> ROW_METHODS = Map.of(
            "insert", "INSERT INTO %s VALUES (?)",
            "upsert", "INSERT INTO %s VALUES (?)",
            "save", "INSERT INTO %s VALUES (?)",
            "insertReturningId", "INSERT INTO %s VALUES (?)",
            "insertIgnore", "INSERT IGNORE INTO %s VALUES (?)",
            "findOneByPk", "SELECT * FROM %s WHERE primary_key = ?",
            "findOneByPkForUpdate", "SELECT * FROM %s WHERE primary_key = ? FOR UPDATE");

    final List<Statement> statements = new ArrayList<>();
    final List<Call> calls = new ArrayList<>();
    /** 没有方法体的方法，也就是 MyBatis 的 mapper 方法：它的语句算在调用它的地方。 */
    final Set<Member> bodiless = new HashSet<>();

    private final Trees trees;
    private final Map<String, String> tableByRowClass;
    private final Map<String, Tree> fields = new HashMap<>();
    private final Map<String, Tree> returnTypes = new HashMap<>();
    private final Deque<String> classes = new ArrayDeque<>();
    private Map<String, VariableTree> locals;
    private String member;
    private CompilationUnitTree unit;

    private SourceSql(Trees trees, Map<String, String> tableByRowClass) {
        this.trees = trees;
        this.tableByRowClass = tableByRowClass;
    }

    /** 读仓库里所有 {@code game-*} 模块的主代码。全部文件都解析：语句里引用的常量可能声明在一个本身没有 SQL 的文件里。 */
    static SourceSql read(Path repository, Map<String, String> tableByRowClass) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(files(repository, "src/main/java", ".java")));
            List<CompilationUnitTree> units = new ArrayList<>();
            task.parse().forEach(units::add);
            SourceSql found = new SourceSql(Trees.instance(task), tableByRowClass);
            units.forEach(found::collectMembers);
            units.forEach(found::scanUnit);
            return found;
        }
    }

    /** 仓库里所有 {@code game-*} 模块这个目录下的这一类文件，次序固定。 */
    static List<Path> files(Path repository, String directory, String suffix) throws IOException {
        List<Path> found = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repository)) {
            for (Path module : modules.filter(m -> m.getFileName().toString().startsWith("game-")).sorted().toList()) {
                Path root = module.resolve(directory);
                if (!Files.isDirectory(root)) {
                    continue;
                }
                try (Stream<Path> files = Files.walk(root)) {
                    files.filter(file -> file.toString().endsWith(suffix)).sorted().forEach(found::add);
                }
            }
        }
        return found;
    }

    private void collectMembers(CompilationUnitTree source) {
        new TreeScanner<Void, Void>() {
            @Override
            public Void visitClass(ClassTree type, Void p) {
                for (Tree declared : type.getMembers()) {
                    if (declared instanceof VariableTree field && field.getInitializer() != null) {
                        fields.put(type.getSimpleName() + "." + field.getName(), field.getInitializer());
                    } else if (declared instanceof MethodTree method && method.getReturnType() != null) {
                        returnTypes.putIfAbsent(type.getSimpleName() + "." + method.getName(), method.getReturnType());
                    }
                }
                return super.visitClass(type, p);
            }
        }.scan(source, null);
    }

    private void scanUnit(CompilationUnitTree source) {
        unit = source;
        locals = new HashMap<>();
        member = "";
        scan(source, null);
    }

    @Override
    public Void scan(Tree tree, Void p) {
        String text = tree == null ? null : text(tree, 0);
        if (text != null) {
            add(tree, text, "");
            return null; // 整个表达式已经求过值，里面的字面量不再各算一遍
        }
        if (!member.isEmpty() && (tree instanceof IdentifierTree || tree instanceof MemberSelectTree)) {
            String referenced = operand(tree, 0);
            if (referenced != null && STATEMENT_HEAD.matcher(referenced).lookingAt()) {
                add(tree, referenced, CONSTANT);
                return null;
            }
        }
        return super.scan(tree, p);
    }

    private void add(Tree tree, String text, String via) {
        statements.add(new Statement(here(), lineOf(tree), text.replace("`", "").replaceAll("\\s+", " "), via));
    }

    private Member here() {
        return new Member(unit.getSourceFile().getName(), member);
    }

    private long lineOf(Tree tree) {
        return unit.getLineMap().getLineNumber(trees.getSourcePositions().getStartPosition(unit, tree));
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree call, Void p) {
        String receiver = "";
        String name = call.getMethodSelect().toString();
        if (call.getMethodSelect() instanceof MemberSelectTree method) {
            ExpressionTree on = method.getExpression();
            receiver = on instanceof IdentifierTree || on instanceof MemberSelectTree ? on.toString() : "?";
            name = method.getIdentifier().toString();
        }
        calls.add(new Call(here(), lineOf(call), receiver, name));
        String statement = rowStatement(name, call.getArguments());
        if (statement != null) {
            add(call, statement, name);
        }
        return super.visitMethodInvocation(call, p);
    }

    /** {@code db.insert(conn, row)}、{@code db.findAll(conn, XxxRow.class, "条件", …)} 这类调用补成一条完整语句；不是就回 null。 */
    private String rowStatement(String method, List<? extends ExpressionTree> arguments) {
        if (ROW_METHODS.containsKey(method)) {
            String table = arguments.size() < 2 ? null : rowTable(arguments.get(1), 0);
            return table == null ? null : ROW_METHODS.get(method).formatted(table);
        }
        int toCondition = method.equals("findAllInShards") ? 2 : 1; // 行类与条件之间还有一个片条件
        for (int i = 0; i + toCondition < arguments.size(); i++) {
            String table = arguments.get(i) instanceof MemberSelectTree type && type.getIdentifier().contentEquals("class")
                    ? tableNamedIn(type) : null;
            if (table != null) {
                return "SELECT " + (method.equals("count") ? "COUNT(*)" : "*") + " FROM " + table + " WHERE "
                        + Objects.requireNonNullElse(operand(arguments.get(i + toCondition), 0), " ")
                        + (method.equals("findAllByKvIn") ? " IN (" : "");
            }
        }
        return null;
    }

    /** 这一行属于哪张表：表达式里写着行类就是它；否则看最左边那个变量声明的类型、再看它的初值，或者最左边那个方法的返回类型。 */
    private String rowTable(Tree row, int depth) {
        String table = tableNamedIn(row);
        if (table != null || depth > MAX_DEPTH) {
            return table;
        }
        Tree leftmost = row;
        for (Tree next = row; next != null; ) {
            leftmost = next;
            next = switch (next) {
                case MemberSelectTree select -> select.getExpression();
                case MethodInvocationTree call when call.getMethodSelect() instanceof MemberSelectTree select -> select.getExpression();
                default -> null;
            };
        }
        if (leftmost instanceof MethodInvocationTree call) {
            String method = call.getMethodSelect().toString();
            return classes.stream().map(type -> tableNamedIn(returnTypes.get(type + "." + method)))
                    .filter(Objects::nonNull).findFirst().orElse(null);
        }
        VariableTree variable = leftmost instanceof IdentifierTree name ? locals.get(name.getName().toString()) : null;
        if (variable == null) {
            return null;
        }
        table = tableNamedIn(variable.getType());
        return table != null || variable.getInitializer() == null ? table : rowTable(variable.getInitializer(), depth + 1);
    }

    private String tableNamedIn(Tree tree) {
        return tree == null ? null : WORD.matcher(tree.toString()).results().map(word -> tableByRowClass.get(word.group()))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /** {@code @Update({"<script>", "…", "</script>"})}：MyBatis 把数组用空格连成一条。 */
    @Override
    public Void visitAnnotation(AnnotationTree annotation, Void p) {
        boolean joined = false;
        for (ExpressionTree argument : annotation.getArguments()) {
            ExpressionTree value = argument instanceof AssignmentTree named ? named.getExpression() : argument;
            String text = value instanceof NewArrayTree array ? join(" ", array.getInitializers(), 0) : null;
            if (text != null) {
                add(value, text, "");
                joined = true;
            }
        }
        return joined ? null : super.visitAnnotation(annotation, p);
    }

    @Override
    public Void visitClass(ClassTree type, Void p) {
        classes.push(type.getSimpleName().toString());
        super.visitClass(type, p);
        classes.pop();
        return null;
    }

    @Override
    public Void visitMethod(MethodTree method, Void p) {
        Map<String, VariableTree> outerLocals = locals;
        String outerMember = member;
        locals = new HashMap<>(outerLocals);
        member = method.getName().toString();
        if (method.getBody() == null) {
            bodiless.add(here());
        }
        super.visitMethod(method, p);
        locals = outerLocals;
        member = outerMember;
        return null;
    }

    @Override
    public Void visitVariable(VariableTree variable, Void p) {
        String outer = member;
        if (outer.isEmpty()) {
            member = variable.getName().toString();
        }
        super.visitVariable(variable, p);
        member = outer;
        // 没有初值（参数、先声明后赋值）也要记，盖掉外层同名的常量：不能拿常量的文本冒充它
        locals.put(variable.getName().toString(), variable);
        return null;
    }

    /** 字符串字面量，或者含字符串的 {@code +} 拼接；别的表达式回 null。 */
    private String text(Tree tree, int depth) {
        return switch (tree) {
            case LiteralTree literal when literal.getValue() instanceof String s -> s;
            case ParenthesizedTree parenthesized -> text(parenthesized.getExpression(), depth);
            case BinaryTree plus when plus.getKind() == Tree.Kind.PLUS ->
                    join("", List.of(plus.getLeftOperand(), plus.getRightOperand()), depth);
            default -> null;
        };
    }

    /** 拼接里的一项：在 {@link #text} 之外还认常量、局部变量与三元表达式；求不出回 null。 */
    private String operand(Tree tree, int depth) {
        String text = text(tree, depth);
        if (text != null || depth > MAX_DEPTH) {
            return text;
        }
        Tree declared = switch (tree) {
            case IdentifierTree name -> initializerOf(name.getName().toString());
            case MemberSelectTree select when select.getExpression() instanceof IdentifierTree owner ->
                    fields.get(owner.getName() + "." + select.getIdentifier());
            default -> null;
        };
        return switch (tree) {
            case ParenthesizedTree parenthesized -> operand(parenthesized.getExpression(), depth);
            case ConditionalExpressionTree choice ->
                    join(" ", List.of(choice.getTrueExpression(), choice.getFalseExpression()), depth + 1);
            default -> declared == null ? null : operand(declared, depth + 1);
        };
    }

    /** 逐项求值再连起来，求不出的项换成一个空格；一项都求不出回 null。 */
    private String join(String separator, List<? extends Tree> parts, int depth) {
        List<String> texts = parts.stream().map(part -> operand(part, depth)).toList();
        return texts.stream().allMatch(Objects::isNull) ? null
                : texts.stream().map(text -> text == null ? " " : text).collect(Collectors.joining(separator));
    }

    private Tree initializerOf(String name) {
        if (locals.containsKey(name)) {
            return locals.get(name).getInitializer();
        }
        return classes.stream().map(type -> fields.get(type + "." + name)).filter(Objects::nonNull).findFirst().orElse(null);
    }
}
