package com.example.capstone.topic.dto.request;

import tools.jackson.databind.JsonNode;
import com.example.capstone.global.validation.TextValidation;

/**
 * 주제의 수강 학기를 바꾸라는 요청. 연도와 학기 각각이 요청에 있었는지(Sent)와 값을 구분한다.
 * 둘 다 없으면 바꾸지 않고, 둘 다 있고 둘 다 null이면 비우며, 하나만 있거나 한쪽만 null이면 입력 오류다.
 */
public record TermChange(boolean yearSent,Integer year,boolean termSent,String term) {
    /** 바꾸지 않음 */
    public static final TermChange NONE=new TermChange(false,null,false,null);
    /** 생성 요청처럼 null을 "보내지 않음"으로 보는 경우 */
    public static TermChange ofNullable(Integer year,String term) { return new TermChange(year!=null,year,term!=null,term); }
    public boolean sent() { return yearSent || termSent; }
    /** JSON null이 아닌 연도 값. 정수가 아니면 허용 밖이고, int에 들지 않는 정수는 범위 검사에 걸리도록 그 방향의 끝 값으로 둔다. */
    public static Integer year(JsonNode value) {
        if(!value.isIntegralNumber()) throw TextValidation.invalid("termYear","invalid","연도는 2000년부터 2100년 사이의 정수로 입력하세요.");
        return value.canConvertToInt()?value.intValue():(value.bigIntegerValue().signum()<0?Integer.MIN_VALUE:Integer.MAX_VALUE);
    }
    /** JSON null이 아닌 학기 값. 글자가 아니면 JSON 표기 그대로 두어 허용 밖의 학기가 된다. */
    public static String term(JsonNode value) { return value.isString()?value.asString():value.toString(); }
}
