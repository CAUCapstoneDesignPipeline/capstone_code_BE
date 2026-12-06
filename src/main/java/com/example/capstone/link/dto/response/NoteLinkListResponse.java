package com.example.capstone.link.dto.response;

import java.util.List;

/** 이 사용자의 연결 목록. 만든 순서다. */
public record NoteLinkListResponse(List<NoteLinkResponse> links) { }
