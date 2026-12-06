package com.example.capstone.topic.dto.request;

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
}
