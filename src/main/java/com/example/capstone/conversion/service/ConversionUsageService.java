package com.example.capstone.conversion.service;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.example.capstone.conversion.config.ConversionProperties;
import com.example.capstone.conversion.dto.response.ConversionUsageResponse;
import com.example.capstone.conversion.repository.ConversionRepository;
import com.example.capstone.global.exception.ApiException;
import com.example.capstone.global.exception.ErrorCode;
import com.example.capstone.global.feature.domain.FeatureFlag;
import com.example.capstone.global.feature.service.FeatureFlagService;
import com.example.capstone.user.repository.AppUserRepository;

/**
 * 필기 변환의 쪽 수 사용량과 서버 전체 지출(#238, docs #73). 한 달은 Asia/Seoul 기준 매달 1일 00:00에 바뀌고,
 * 쪽은 작업을 접수한 달에 센다(작업의 usage_period). 작업을 끝내는 길의 정산은 ConversionRepository가 상태를 바꾸는 문장과 함께 한다.
 */
@Service
public class ConversionUsageService {
    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");
    private final ConversionRepository db;private final ConversionProperties config;private final Clock clock;private final AppUserRepository users;private final FeatureFlagService features;private final ConversionService conversions;
    public ConversionUsageService(ConversionRepository db,ConversionProperties config,Clock clock,AppUserRepository users,FeatureFlagService features,ConversionService conversions) { this.db=db;this.config=config;this.clock=clock;this.users=users;this.features=features;this.conversions=conversions; }

    /** 그 시각이 속한 달의 1일(Asia/Seoul). conversion_page_usage·conversion_spend의 period다. */
    public static LocalDate periodOf(Instant at) { return at.atZone(ZONE).toLocalDate().withDayOfMonth(1); }
    /** 그 달 다음 달 1일 00:00(Asia/Seoul)의 시각. */
    public static Instant resetAt(LocalDate period) { return period.plusMonths(1).atStartOfDay(ZONE).toInstant(); }
    public LocalDate currentPeriod() { return periodOf(clock.instant()); }

    /**
     * GET /conversion-usage. 필기 변환이 이 계정에 꺼져 있으면 404다. 답하기 전에 이 계정의 마감 지난 작업을 끝내고 잡아 둔 쪽을 돌려준다.
     * 변환 설정이 꺼진 서버에서도 같은 형태로 답한다(externalProvider가 없으면 앱이 필기 여부를 묻지 않는다).
     */
    @Transactional public ConversionUsageResponse current(UUID user) {
        features.requireFor(FeatureFlag.CONVERT_HANDWRITING,user);
        users.lockById(user).orElseThrow(ConversionErrors::missing);db.expireJobs(user);
        LocalDate period=currentPeriod();var row=db.usage(user,period);
        return new ConversionUsageResponse(row==null?0:row.path("used_pages").asInt(),row==null?0:row.path("reserved_pages").asInt(),config.monthlyPageLimit(),resetAt(period),externalProvider());
    }

    /**
     * 앱이 "손으로 쓴 내용이 있나요?"를 묻고 외부 전송 안내에 보일 회사. 질문을 보인 뒤 503을 받지 않도록 필기 변환을 받을 수 있는 설정
     * (변환이 켜져 있고, 식별자·쪽당 비용·한 달 예산이 있음)일 때만 준다. 아니면 null이라 필드가 없다.
     */
    public String externalProvider() { return config.handwritingBudgeted() && conversions.configured()?config.externalProvider():null; }

    /**
     * 새 필기 변환 작업이 파일의 쪽 수 전부를 이번 달에 잡아 둔다. 작업을 만드는 트랜잭션 안에서 불러야 한다(그래서 이미 열린 트랜잭션이 없으면 오류다).
     * 한도를 넘게 되면 409 CONVERSION_PAGE_LIMIT_EXCEEDED이고 아무것도 바꾸지 않는다. 돌려주는 달을 작업의 usage_period에 넣는다.
     */
    @Transactional(propagation=Propagation.MANDATORY) public LocalDate reserve(UUID user,int pages) {
        LocalDate period=currentPeriod();
        if(!db.reservePages(user,period,pages,config.monthlyPageLimit())) {
            var row=db.usage(user,period);var details=new LinkedHashMap<String,Object>();
            details.put("usedPages",row==null?0:row.path("used_pages").asInt());details.put("pendingPages",row==null?0:row.path("reserved_pages").asInt());details.put("limitPages",config.monthlyPageLimit());details.put("requestedPages",pages);details.put("resetAt",resetAt(period).toString());
            throw new ApiException(ErrorCode.CONVERSION_PAGE_LIMIT_EXCEEDED,"이번 달에 변환할 수 있는 쪽 수를 넘었습니다.",details);
        }
        return period;
    }

    /**
     * 쪽을 AI 서버로 보내기 직전에 부른다. 이번 달 지출에 쪽 호출 하나의 추정 비용을 더하고, 더한 값이 한 달 예산을 넘게 되면 올리지 않고 false다(그 쪽은 보내지 않는다).
     * 긴 트랜잭션에 묶이지 않도록 자기 트랜잭션에서 바로 확정한다. 설정에 쪽당 비용이나 예산이 없으면 false다.
     */
    @Transactional(propagation=Propagation.REQUIRES_NEW) public boolean spendPageCall() {
        long cost=config.handwritingPageCostMicrounits(),budget=config.handwritingMonthlyBudgetMicrounits();
        return cost>0 && budget>0 && db.spend(currentPeriod(),cost,budget);
    }

    /** 이번 달 예산으로 쪽 호출을 하나도 더 보낼 수 없는가. 새 필기 변환 작업을 503으로 거절하는 판정에 쓴다. */
    @Transactional(readOnly=true) public boolean budgetExhausted() {
        long cost=config.handwritingPageCostMicrounits(),budget=config.handwritingMonthlyBudgetMicrounits();var row=db.spendRow(currentPeriod());
        return cost<=0 || budget<=0 || (row==null?0:row.path("cost_microunits").asLong())+cost>budget;
    }
}
