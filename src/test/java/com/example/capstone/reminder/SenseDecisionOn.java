package com.example.capstone.reminder;

import java.io.InputStream;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;

/**
 * 판정 사용 설정(sense.decision.enabled)만 켠 기준. 운영 기준 파일(reminder/criteria.json)을 읽어 그 값 하나만 바꾼다.
 * 설정은 서버가 뜰 때 한 번 읽는 파일 값이라 시험은 이 설정을 가져온(@Import) 컨텍스트에서만 켜진다.
 */
@TestConfiguration(proxyBeanMethods = false)
public class SenseDecisionOn {
    @Bean
    @Primary
    ReminderCriteria senseDecisionCriteria(ObjectMapper mapper) throws Exception {
        try (InputStream in = SenseDecisionOn.class.getResourceAsStream("/reminder/criteria.json")) {
            ObjectNode config = (ObjectNode) mapper.readTree(in);
            ((ObjectNode) config.path("sense").path("decision")).put("enabled", true);
            return new ReminderCriteria(ReminderCriteriaConfig.parse(config, mapper));
        }
    }
}
