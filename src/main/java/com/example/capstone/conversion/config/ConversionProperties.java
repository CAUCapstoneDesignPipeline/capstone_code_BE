package com.example.capstone.conversion.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 파일 변환 설정. 필기 변환(#238, docs #73)의 키는 뒤의 넷이다.
 * <ul>
 *   <li>monthlyPageLimit: 계정 하나가 한 달에 필기의 길로 옮길 수 있는 쪽 수(0~100000). 0이면 막지 않되 쓴 쪽은 센다.</li>
 *   <li>handwritingProvider: 쪽 이미지를 받는 외부 모델 회사의 식별자. 비어 있으면 필기 변환 요청을 받지 않는다(1~80자).</li>
 *   <li>handwritingMonthlyBudgetMicrounits: 서버 전체가 한 달에 필기 변환에 쓸 수 있는 예산. 양수여야 필기 변환을 받는다(상한 10^15).</li>
 *   <li>handwritingPageCostMicrounits: AI 쪽 호출 하나의 추정 비용. 양수여야 필기 변환을 받는다.</li>
 * </ul>
 * 범위를 벗어난 값은 시작할 때 거절한다. 한도를 조용히 없애거나 바꿔 버리지 않기 위해서다.
 */
@ConfigurationProperties("capstone.conversion")
public record ConversionProperties(boolean enabled,String storageRoot,String validatorJar,
        @DefaultValue("30") int validationSeconds,@DefaultValue("120") int callSeconds,
        @DefaultValue("false") boolean workerEnabled,long budgetMicrounits,String currency,
        @DefaultValue("0") int monthlyPageLimit,String handwritingProvider,
        @DefaultValue("0") long handwritingMonthlyBudgetMicrounits,@DefaultValue("0") long handwritingPageCostMicrounits) {
    public static final int MAX_MONTHLY_PAGE_LIMIT=100_000;
    public static final int MAX_PROVIDER_LENGTH=80;
    /** 예산과 쪽당 비용의 상한(10^15). 지출 합이 bigint 범위를 넘지 않게 한다. */
    public static final long MAX_MICROUNITS=1_000_000_000_000_000L;
    public ConversionProperties {
        if(monthlyPageLimit<0 || monthlyPageLimit>MAX_MONTHLY_PAGE_LIMIT)throw new IllegalArgumentException("capstone.conversion.monthly-page-limit must be between 0 and "+MAX_MONTHLY_PAGE_LIMIT);
        if(handwritingMonthlyBudgetMicrounits<0 || handwritingPageCostMicrounits<0 || handwritingMonthlyBudgetMicrounits>MAX_MICROUNITS || handwritingPageCostMicrounits>MAX_MICROUNITS)throw new IllegalArgumentException("capstone.conversion.handwriting-*-microunits must be between 0 and "+MAX_MICROUNITS);
        if(handwritingProvider!=null && handwritingProvider.strip().codePointCount(0,handwritingProvider.strip().length())>MAX_PROVIDER_LENGTH)throw new IllegalArgumentException("capstone.conversion.handwriting-provider must be at most "+MAX_PROVIDER_LENGTH+" characters");
    }
    public boolean bounded() { return validationSeconds>=1 && validationSeconds<=30 && callSeconds>=1 && callSeconds<=120; }
    /** GET /conversion-usage의 externalProvider. 설정이 비어 있으면 null이라 필드가 없다. */
    public String externalProvider() { return handwritingProvider==null || handwritingProvider.isBlank()?null:handwritingProvider.strip(); }
    /** 필기 변환을 받기 위한 서버 설정 가운데 이 설정 묶음이 맡는 것(식별자, 쪽당 추정 비용, 한 달 예산). AI 서버 호출 설정은 필기 흐름이 함께 본다. */
    public boolean handwritingBudgeted() { return externalProvider()!=null && handwritingPageCostMicrounits>0 && handwritingMonthlyBudgetMicrounits>0; }
}
