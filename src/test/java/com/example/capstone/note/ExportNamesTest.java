package com.example.capstone.note;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.example.capstone.note.service.ExportNames;
import static org.assertj.core.api.Assertions.assertThat;

/** 내보내기 이름 고치기(api/rules.md "내보내기"): 순서, 빈 이름, 예약 이름, 겹침. */
class ExportNamesTest {
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "프로세스와 스레드|프로세스와 스레드",
            "a:b*c?d|a_b_c_d",
            "x\"y<z>w\\v|x_y_z_w_v",
            "끝에 점...|끝에 점",
            "끝에 공백 . . |끝에 공백",
            ".hidden|.hidden",
            "v1.2|v1.2",
    })
    void 못_쓰는_글자는_바꾸고_끝의_점과_공백은_뗀다(String raw, String expected) {
        assertThat(ExportNames.clean(raw)).isEqualTo(expected);
    }

    @Test
    void 구분자와_공백뿐인_이름도_밑줄이_된다() {
        assertThat(ExportNames.clean("a/b")).isEqualTo("a_b");
        assertThat(ExportNames.clean("|")).isEqualTo("_");
        assertThat(ExportNames.clean("   ")).isEqualTo("_");
    }

    @Test
    void 제어_문자는_밑줄로_바꾼다() {
        assertThat(ExportNames.clean("a\tb\nc\u0000d\u007fe")).isEqualTo("a_b_c_d_e");
        // 제어 문자를 바꾼 뒤에 끝에 오면 점·공백이 아니므로 남는다.
        assertThat(ExportNames.clean("끝\n")).isEqualTo("끝_");
    }

    @ParameterizedTest
    @CsvSource({".", "..", "...", ". .", "'. . .'"})
    void 점뿐인_이름은_밑줄이_된다(String raw) {
        assertThat(ExportNames.clean(raw)).isEqualTo("_");
    }

    @ParameterizedTest
    @CsvSource({"CON,_CON", "con,_con", "Nul,_Nul", "PRN,_PRN", "aux,_aux", "COM1,_COM1", "com9,_com9", "LPT1,_LPT1", "lpt9,_lpt9",
            "CON.v2,_CON.v2", "nul.txt,_nul.txt", "'CON .v2',_CON .v2", "'nul.',_nul"})
    void 예약_이름은_앞에_밑줄을_붙인다(String raw, String expected) {
        assertThat(ExportNames.clean(raw)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"COM0", "COM10", "LPT0", "CONSOLE", "NULL", "xCON", "CON1", "COM", "AUX2", "a.CON"})
    void 예약_이름이_아니면_그대로_둔다(String raw) {
        assertThat(ExportNames.clean(raw)).isEqualTo(raw);
    }

    @Test
    void 고친_이름은_빈_조각이나_점_조각이나_구분자를_담지_않는다() {
        for (String raw : new String[] {".", "..", "...", "/", "a/b", "\\..\\x", "../x", " .. ", "CON/..", "/etc/passwd"}) {
            String cleaned = ExportNames.clean(raw);
            assertThat(cleaned).isNotEmpty().isNotIn(".", "..").doesNotContain("/", "\\");
        }
    }

    @Test
    void 겹치는_이름은_번호를_붙이고_번호도_겹치면_다음_번호를_쓴다() {
        var folder = new ExportNames.Folder();
        assertThat(folder.claim("노트", ".md")).isEqualTo("노트.md");
        assertThat(folder.claim("노트", ".md")).isEqualTo("노트 (1).md");
        assertThat(folder.claim("노트", ".md")).isEqualTo("노트 (2).md");
        // 번호를 붙인 이름과 같은 제목이 뒤에 오면 그것도 피한다.
        assertThat(folder.claim("노트 (1)", ".md")).isEqualTo("노트 (1) (1).md");
        assertThat(folder.claim("Doc", ".md")).isEqualTo("Doc.md");
    }

    @Test
    void 대소문자만_다른_이름도_겹친_것으로_본다() {
        var folder = new ExportNames.Folder();
        assertThat(folder.claim("README", ".md")).isEqualTo("README.md");
        assertThat(folder.claim("readme", ".md")).isEqualTo("readme (1).md");
        assertThat(folder.claim("ReadMe", ".md")).isEqualTo("ReadMe (2).md");
    }

    @Test
    void 폴더와_파일은_같은_이름_공간이다() {
        var folder = new ExportNames.Folder();
        assertThat(folder.claim("a.md", "")).isEqualTo("a.md");
        assertThat(folder.claim("a", ".md")).isEqualTo("a (1).md");
        assertThat(folder.claim("A.MD", "")).isEqualTo("A.MD (1)");
    }
}
