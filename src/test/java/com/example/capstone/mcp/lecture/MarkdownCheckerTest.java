package com.example.capstone.mcp.lecture;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.capstone.mcp.lecture.MarkdownChecker.Issue;
import com.example.capstone.mcp.lecture.MarkdownChecker.Mode;
import com.example.capstone.mcp.lecture.MarkdownChecker.Severity;

import static org.assertj.core.api.Assertions.assertThat;

/** 강의 노트 규칙(mcp/guides/lecture_notes.md) 검사. 규칙마다 통과·실패 예시를 둔다. */
class MarkdownCheckerTest {

    private static List<String> rules(String body) {
        return MarkdownChecker.check(body, Mode.BODY).stream()
                .map(issue -> issue.severity().json() + ":" + issue.rule() + "@" + issue.line()).toList();
    }

    @Test
    void cleanLectureBodyPasses() {
        String body = """
                ## Gradient Descent

                gradient descent는 손실 함수 $L(\\theta)$를 최소화하는 방법이야. 학습률 $\\eta$가 크면 발산한다.

                $$
                \\begin{aligned}
                \\theta_{t+1} &= \\theta_t - \\eta \\nabla L(\\theta_t) \\\\
                &= \\theta_t - \\eta g_t
                \\end{aligned}
                $$

                | 기호 | 의미 |
                | --- | --- |
                | $\\lVert x \\rVert$ | 벡터 크기 |

                > [!TIP]
                > 가격이 \\$5라면 수식이 아니다.

                ```python
                alpha = 0.1  # α도 코드 안에서는 괜찮다
                x_i = x ** 2
                ```

                인라인 코드 `\\frac{a}{b}`와 `x_{i}`도 그대로 둔다.

                ```mermaid
                stateDiagram-v2
                  q0 --> q1: a
                ```
                """;
        assertThat(MarkdownChecker.check(body, Mode.BODY)).isEmpty();
    }

    @Test
    void codeFenceNeedsLanguageAndNoMath() {
        assertThat(rules("```\nint x;\n```\n")).containsExactly("error:code_fence_language@1");
        assertThat(rules("```math\nx^2\n```\n")).containsExactly("error:math_in_code_block@1");
        assertThat(rules("```java\nint x;\n")).containsExactly("error:unclosed_code_fence@1");
        assertThat(rules("~~~~sql\nselect 1;\n~~~\nstill code\n")).containsExactly("error:unclosed_code_fence@1");
    }

    @Test
    void noteTitleIsNotRepeatedAsH1() {
        assertThat(rules("# Regular Expression\n\n## 개념\n")).containsExactly("error:h1_in_body@1");
        assertThat(rules("## 개념\n### 세부\n")).isEmpty();
    }

    @Test
    void inlineMathDelimiters() {
        assertThat(rules("값은 $ x_i $ 이다.\n")).containsExactly("error:math_delimiter_space@1");
        assertThat(rules("값은 $x_i$ 이다.\n")).isEmpty();
        assertThat(rules("가격은 $5와 $10이다.\n")).containsExactly("warning:unescaped_dollar@1", "warning:unescaped_dollar@1");
        assertThat(rules("한 줄 $$x^2$$ 수식\n")).containsExactly("error:block_math_inline@1");
        assertThat(rules("$$\nx^2\n")).containsExactly("error:unclosed_math_block@1");
    }

    @Test
    void mathOutsideDelimiters() {
        assertThat(rules("확률은 α와 β로 정한다.\n")).containsExactly("error:unicode_math_symbol@1");
        assertThat(rules("A → B로 바뀐다.\n")).containsExactly("error:unicode_math_symbol@1");
        assertThat(rules("읽기·쓰기는 괜찮다.\n")).isEmpty();
        assertThat(rules("평균은 \\frac{1}{n}이다.\n")).containsExactly("error:raw_latex@1");
        assertThat(rules("x_{i}는 i번째 값이다.\n")).containsExactly("error:raw_script@1");
        assertThat(rules("x_i는 i번째 값이다.\n")).containsExactly("warning:raw_script@1");
        assertThat(rules("변수 max_len은 snake_case다.\n")).isEmpty();
    }

    @Test
    void mathEnvironmentAndStructure() {
        assertThat(rules("$$\n\\begin{align}\na &= b\n\\end{align}\n$$\n")).containsExactly("error:align_environment@1");
        assertThat(rules("$\\frac{1}{2$\n")).containsExactly("error:math_structure@1");
        assertThat(rules("$\\left( x$\n")).containsExactly("error:math_structure@1");
        assertThat(rules("$$\n\\begin{aligned}\na\n\\end{cases}\n$$\n")).containsExactly("error:math_structure@1");
    }

    @Test
    void tableMathMustNotUsePipe() {
        String table = "| 식 | 뜻 |\n| --- | --- |\n| $|x|$ | 절댓값 |\n";
        assertThat(rules(table)).contains("error:table_math_pipe@3");
        assertThat(rules("| 식 | 뜻 |\n| --- | --- |\n| $\\vert x \\vert$ | 절댓값 |\n")).isEmpty();
    }

    @Test
    void calloutTypes() {
        assertThat(rules("> [!NOTE]\n> 내용\n")).isEmpty();
        assertThat(rules("> [!IMPORTANT]\n> 내용\n")).containsExactly("warning:callout_type@1");
    }

    @Test
    void fullNoteStartsWithSource() {
        String good = LectureNoteFormat.body("Lec03.pdf", "## 개념\n본문\n");
        assertThat(good).startsWith("> 원본: Lec03.pdf\n\n## 개념");
        assertThat(MarkdownChecker.check(good, Mode.FULL_NOTE)).isEmpty();

        List<Issue> noSource = MarkdownChecker.check("## 개념\n본문\n", Mode.FULL_NOTE);
        assertThat(noSource).extracting(Issue::rule).containsExactly("missing_source");
        assertThat(noSource.getFirst().severity()).isEqualTo(Severity.ERROR);

        List<Issue> withTitle = MarkdownChecker.check("# 03 Regular Expression\n\n" + good, Mode.FULL_NOTE);
        assertThat(withTitle).extracting(Issue::rule).containsExactlyInAnyOrder("h1_in_body", "missing_source");

        assertThat(MarkdownChecker.check("", Mode.FULL_NOTE)).extracting(Issue::rule).containsExactly("missing_source");
    }
}
