package com.example.capstone.mcp.lecture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonValue;

/**
 * 강의 노트 규칙(mcp/guides/lecture_notes.md) 중 기계적으로 판단할 수 있는 것을 검사한다.
 * 코드 블록, 인라인 코드, 수식 구간을 먼저 가려 낸 뒤 나머지 본문을 본다.
 * KaTeX 문법 전체를 해석하지는 않고 괄호·환경 짝처럼 구조가 깨진 경우만 잡는다.
 */
public final class MarkdownChecker {

    public enum Severity {
        ERROR, WARNING;

        @JsonValue
        public String json() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** line은 1부터 센다. 본문 전체에 대한 문제는 0이다. */
    public record Issue(Severity severity, String rule, int line, String message, String excerpt) {
    }

    /**
     * BODY: 저장 전 본문(서버가 원본 줄을 붙인다). FULL_NOTE: 저장된 노트 전체(첫 줄이 원본 줄이어야 한다).
     * 앱은 노트 제목을 본문 위에 따로 보여 주므로 두 경우 모두 본문에 # 제목을 쓰지 않는다.
     */
    public enum Mode { BODY, FULL_NOTE }

    private static final Pattern FENCE = Pattern.compile("^ {0,3}(`{3,}|~{3,})(.*)$");
    private static final Pattern H1 = Pattern.compile("^ {0,3}#(?:\\s+.*)?$");
    private static final Pattern CALLOUT = Pattern.compile("^\\s*>\\s*\\[!([^\\]]*)\\]");
    private static final Set<String> CALLOUT_TYPES = Set.of("NOTE", "TIP", "WARNING");
    private static final Set<String> MATH_LANGUAGES = Set.of("math", "latex", "tex", "katex");
    private static final Pattern ALIGN = Pattern.compile("\\\\begin\\{(align\\*?|eqnarray\\*?)\\}");
    private static final Pattern LATEX_COMMAND = Pattern.compile("\\\\([A-Za-z]+)");
    private static final Set<String> KNOWN_LATEX = Set.of(
            "frac", "dfrac", "tfrac", "hat", "bar", "tilde", "vec", "dot", "ddot", "overline", "underline", "sqrt",
            "sum", "prod", "int", "iint", "oint", "lim", "limsup", "liminf", "max", "min", "sup", "inf", "arg",
            "argmax", "argmin", "log", "ln", "exp", "sin", "cos", "tan", "det",
            "alpha", "beta", "gamma", "delta", "epsilon", "varepsilon", "zeta", "eta", "theta", "vartheta", "iota",
            "kappa", "lambda", "mu", "nu", "xi", "pi", "rho", "sigma", "tau", "upsilon", "phi", "varphi", "chi",
            "psi", "omega", "Gamma", "Delta", "Theta", "Lambda", "Xi", "Pi", "Sigma", "Phi", "Psi", "Omega",
            "cdot", "times", "div", "pm", "mp", "le", "leq", "ge", "geq", "neq", "ne", "approx", "equiv", "sim",
            "propto", "infty", "partial", "nabla", "forall", "exists", "in", "notin", "subset", "subseteq",
            "supset", "supseteq", "cup", "cap", "emptyset", "varnothing", "land", "lor", "lnot", "neg", "to",
            "rightarrow", "leftarrow", "Rightarrow", "Leftarrow", "leftrightarrow", "Leftrightarrow", "mapsto",
            "implies", "iff", "mathbf", "mathrm", "mathcal", "mathbb", "mathit", "boldsymbol", "text", "operatorname",
            "left", "right", "begin", "end", "vert", "lVert", "rVert", "lvert", "rvert", "langle", "rangle",
            "ldots", "cdots", "vdots", "ddots", "binom", "choose", "mod", "bmod", "pmod", "top", "perp");
    private static final Pattern BRACED_SCRIPT = Pattern.compile("[A-Za-z0-9)\\]}][_^]\\{");
    private static final Pattern BARE_SCRIPT = Pattern.compile("(?<![A-Za-z0-9_])[A-Za-z][_^][A-Za-z0-9](?![A-Za-z0-9_])");
    private static final Pattern ENV = Pattern.compile("\\\\(begin|end)\\{([^}]*)\\}");
    private static final Pattern LEFT_RIGHT = Pattern.compile("\\\\(left|right)(?![A-Za-z])");

    private MarkdownChecker() {
    }

    public static List<Issue> check(String markdown, Mode mode) {
        List<Issue> issues = new ArrayList<>();
        String[] lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        Fence fence = null;
        int mathStart = 0;
        StringBuilder mathBlock = null;
        int firstContentLine = 0;
        for (int index = 0; index < lines.length; index++) {
            String line = lines[index];
            int number = index + 1;
            if (fence != null) {
                if (fence.closes(line)) {
                    fence = null;
                }
                continue;
            }
            if (mathBlock != null) {
                if (line.trim().equals("$$")) {
                    checkMath(issues, mathBlock.toString(), mathStart, false);
                    mathBlock = null;
                } else {
                    mathBlock.append(line).append('\n');
                }
                continue;
            }
            if (!line.isBlank() && firstContentLine == 0) {
                firstContentLine = number;
            }
            Matcher open = FENCE.matcher(line);
            if (open.matches()) {
                String marker = open.group(1);
                String info = open.group(2).trim();
                String language = info.isEmpty() ? "" : info.split("\\s+")[0].toLowerCase(Locale.ROOT);
                if (language.isEmpty()) {
                    issues.add(new Issue(Severity.ERROR, "code_fence_language", number,
                            "코드 블록에 언어를 적어야 합니다 (예: ```java, 언어가 없으면 ```text).", excerpt(line)));
                } else if (MATH_LANGUAGES.contains(language)) {
                    issues.add(new Issue(Severity.ERROR, "math_in_code_block", number,
                            "수식을 코드 블록에 넣지 않습니다. $$ 블록 수식으로 바꾸세요.", excerpt(line)));
                }
                fence = new Fence(marker.charAt(0), marker.length(), number);
                continue;
            }
            if (line.trim().equals("$$")) {
                mathBlock = new StringBuilder();
                mathStart = number;
                continue;
            }
            if (H1.matcher(line).matches()) {
                issues.add(new Issue(Severity.ERROR, "h1_in_body", number,
                        "본문에는 # 제목을 쓰지 않습니다. 노트 제목이 그 역할을 하니 ##부터 쓰세요.", excerpt(line)));
            }
            Matcher callout = CALLOUT.matcher(line);
            if (callout.find() && !CALLOUT_TYPES.contains(callout.group(1).trim())) {
                issues.add(new Issue(Severity.WARNING, "callout_type", number,
                        "callout은 [!NOTE], [!TIP], [!WARNING]만 씁니다.", excerpt(line)));
            }
            checkTextLine(issues, line, number);
        }
        if (fence != null) {
            issues.add(new Issue(Severity.ERROR, "unclosed_code_fence", fence.line(),
                    "코드 블록이 닫히지 않았습니다.", excerpt(lines[fence.line() - 1])));
        }
        if (mathBlock != null) {
            issues.add(new Issue(Severity.ERROR, "unclosed_math_block", mathStart,
                    "$$ 블록 수식이 닫히지 않았습니다. 닫는 $$를 별도 줄에 두세요.", "$$"));
        }
        if (mode == Mode.FULL_NOTE
                && (firstContentLine == 0 || !lines[firstContentLine - 1].strip().startsWith(LectureNoteFormat.SOURCE_PREFIX))) {
            issues.add(new Issue(Severity.ERROR, "missing_source", Math.max(firstContentLine, 1),
                    "노트 맨 위에 원본 강의자료 파일명 줄(" + LectureNoteFormat.SOURCE_PREFIX + " 파일명)이 있어야 합니다.",
                    firstContentLine == 0 ? "" : excerpt(lines[firstContentLine - 1])));
        }
        issues.sort((a, b) -> a.line() != b.line() ? Integer.compare(a.line(), b.line())
                : a.severity().compareTo(b.severity()));
        return issues;
    }

    public static boolean hasErrors(List<Issue> issues) {
        return issues.stream().anyMatch(issue -> issue.severity() == Severity.ERROR);
    }

    /** 코드·수식 밖 본문 한 줄. 인라인 코드를 지운 뒤 $...$ 구간을 찾아 안팎을 따로 본다. */
    private static void checkTextLine(List<Issue> issues, String raw, int number) {
        String line = blankInlineCode(raw);
        boolean tableRow = line.trim().startsWith("|");
        StringBuilder outside = new StringBuilder();
        int at = 0;
        while (at < line.length()) {
            char c = line.charAt(at);
            if (c == '\\' && at + 1 < line.length()) {
                outside.append(c).append(line.charAt(at + 1));
                at += 2;
                continue;
            }
            if (c != '$') {
                outside.append(c);
                at++;
                continue;
            }
            if (at + 1 < line.length() && line.charAt(at + 1) == '$') {
                int close = line.indexOf("$$", at + 2);
                issues.add(new Issue(Severity.ERROR, "block_math_inline", number,
                        "블록 수식은 $$를 각각 별도 줄에 둡니다. 줄 안 수식이면 $...$를 쓰세요.", excerpt(raw)));
                if (close < 0) {
                    break;
                }
                checkMath(issues, line.substring(at + 2, close), number, tableRow);
                outside.append(' ');
                at = close + 2;
                continue;
            }
            int close = closingDollar(line, at + 1);
            if (close < 0) {
                issues.add(new Issue(Severity.WARNING, "unescaped_dollar", number,
                        "닫히지 않은 $가 있습니다. 금액처럼 수식이 아니면 \\$로 쓰세요.", excerpt(raw)));
                outside.append(' ');
                at++;
                continue;
            }
            String math = line.substring(at + 1, close);
            if (math.isBlank()) {
                outside.append(' ');
                at = close + 1;
                continue;
            }
            if (Character.isWhitespace(math.charAt(0)) || Character.isWhitespace(math.charAt(math.length() - 1))) {
                issues.add(new Issue(Severity.ERROR, "math_delimiter_space", number,
                        "$와 수식 사이에 공백을 두지 않습니다 ($x_i$ O, $ x_i $ X).", excerpt(raw)));
            }
            checkMath(issues, math, number, tableRow);
            outside.append(' ');
            at = close + 1;
        }
        checkPlainText(issues, outside.toString(), raw, number);
    }

    /** 다음 $ 위치. 앞이 \이면 건너뛰고, 닫는 $ 바로 뒤가 숫자면 금액으로 보고 닫는 것으로 치지 않는다. */
    private static int closingDollar(String line, int from) {
        for (int i = from; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '$') {
                boolean digitAfter = i + 1 < line.length() && Character.isDigit(line.charAt(i + 1));
                return digitAfter ? -1 : i;
            }
        }
        return -1;
    }

    private static void checkPlainText(List<Issue> issues, String text, String raw, int number) {
        int[] symbols = text.codePoints().filter(MarkdownChecker::isMathSymbol).distinct().toArray();
        if (symbols.length > 0) {
            StringBuilder found = new StringBuilder();
            for (int symbol : symbols) {
                found.appendCodePoint(symbol).append(' ');
            }
            issues.add(new Issue(Severity.ERROR, "unicode_math_symbol", number,
                    "수학 기호를 유니코드로 쓰지 않습니다 (" + found.toString().trim() + "). $\\alpha$처럼 수식으로 감싸세요.",
                    excerpt(raw)));
        }
        Matcher command = LATEX_COMMAND.matcher(text);
        while (command.find()) {
            if (KNOWN_LATEX.contains(command.group(1))) {
                issues.add(new Issue(Severity.ERROR, "raw_latex", number,
                        "LaTeX 명령(\\" + command.group(1) + ")이 수식 밖에 있습니다. $...$ 안에 쓰세요.", excerpt(raw)));
                break;
            }
        }
        if (BRACED_SCRIPT.matcher(text).find()) {
            issues.add(new Issue(Severity.ERROR, "raw_script", number,
                    "아래첨자·위첨자(_{...}, ^{...})가 수식 밖에 있습니다. $...$ 안에 쓰세요.", excerpt(raw)));
        } else if (BARE_SCRIPT.matcher(text).find()) {
            issues.add(new Issue(Severity.WARNING, "raw_script", number,
                    "x_i, x^2 같은 표현이 수식 밖에 있습니다. 수식이면 $...$ 안에 쓰세요.", excerpt(raw)));
        }
    }

    private static void checkMath(List<Issue> issues, String math, int number, boolean tableRow) {
        if (ALIGN.matcher(math).find()) {
            issues.add(new Issue(Severity.ERROR, "align_environment", number,
                    "align 대신 블록 수식 안에서 aligned 환경을 씁니다.", excerpt(math)));
        }
        if (tableRow && math.indexOf('|') >= 0) {
            issues.add(new Issue(Severity.ERROR, "table_math_pipe", number,
                    "표 안의 수식에서는 | 대신 \\vert, \\lVert, \\rVert를 씁니다.", excerpt(math)));
        }
        String structure = structureProblem(math);
        if (structure != null) {
            issues.add(new Issue(Severity.ERROR, "math_structure", number, structure, excerpt(math)));
        }
    }

    /** 중괄호, \left·\right, \begin·\end 짝. 문제가 없으면 null. */
    static String structureProblem(String math) {
        int depth = 0;
        for (int i = 0; i < math.length(); i++) {
            char c = math.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth < 0) {
                return "수식의 닫는 중괄호 }가 여는 것보다 많습니다.";
            }
        }
        if (depth > 0) {
            return "수식의 중괄호 {가 닫히지 않았습니다.";
        }
        Matcher leftRight = LEFT_RIGHT.matcher(math);
        int open = 0;
        while (leftRight.find()) {
            open += leftRight.group(1).equals("left") ? 1 : -1;
            if (open < 0) {
                return "수식의 \\right 앞에 짝이 되는 \\left가 없습니다.";
            }
        }
        if (open != 0) {
            return "수식의 \\left와 \\right 짝이 맞지 않습니다.";
        }
        Deque<String> environments = new ArrayDeque<>();
        Matcher env = ENV.matcher(math);
        while (env.find()) {
            if (env.group(1).equals("begin")) {
                environments.push(env.group(2));
            } else if (environments.isEmpty() || !environments.pop().equals(env.group(2))) {
                return "수식의 \\begin{...}과 \\end{...} 짝이 맞지 않습니다.";
            }
        }
        return environments.isEmpty() ? null : "수식의 \\begin{" + environments.peek() + "}이 닫히지 않았습니다.";
    }

    private static String blankInlineCode(String line) {
        StringBuilder out = new StringBuilder(line);
        int at = 0;
        while (at < line.length()) {
            if (line.charAt(at) != '`') {
                at++;
                continue;
            }
            int run = at;
            while (run < line.length() && line.charAt(run) == '`') {
                run++;
            }
            String ticks = line.substring(at, run);
            int close = line.indexOf(ticks, run);
            while (close >= 0 && close + ticks.length() < line.length() && line.charAt(close + ticks.length()) == '`') {
                close = line.indexOf(ticks, close + ticks.length() + 1);
            }
            if (close < 0) {
                at = run;
                continue;
            }
            for (int i = at; i < close + ticks.length(); i++) {
                out.setCharAt(i, ' ');
            }
            at = close + ticks.length();
        }
        return out.toString();
    }

    private static boolean isMathSymbol(int codePoint) {
        if (codePoint >= 0x0391 && codePoint <= 0x03C9 && codePoint != 0x03A2) {
            return true;
        }
        return switch (codePoint) {
            case '∀', '∃', '∄', '∈', '∉', '∋', '∑', '∏', '∫', '∬', '∮', '√', '∞', '≤', '≥', '≠', '≈', '≡', '∼', '∝',
                 '→', '←', '↔', '⇒', '⇐', '⇔', '↦', '×', '÷', '±', '∓', '∂', '∇', '⊂', '⊆', '⊃', '⊇', '∪', '∩',
                 '∧', '∨', '¬', '∅', 'ℝ', 'ℕ', 'ℤ', 'ℚ', 'ℂ', '⊕', '⊗', '∘', '⊥', '⟨', '⟩', '‖' -> true;
            default -> false;
        };
    }

    private static String excerpt(String text) {
        String trimmed = text.strip();
        return trimmed.codePointCount(0, trimmed.length()) <= 80 ? trimmed
                : trimmed.substring(0, trimmed.offsetByCodePoints(0, 79)) + "…";
    }

    private record Fence(char marker, int length, int line) {
        boolean closes(String text) {
            String trimmed = text.strip();
            if (trimmed.length() < length || text.length() - text.stripLeading().length() > 3) {
                return false;
            }
            for (int i = 0; i < trimmed.length(); i++) {
                if (trimmed.charAt(i) != marker) {
                    return false;
                }
            }
            return true;
        }
    }
}
