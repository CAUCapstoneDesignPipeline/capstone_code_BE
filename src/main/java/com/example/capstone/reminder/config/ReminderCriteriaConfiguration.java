package com.example.capstone.reminder.config;

import java.io.IOException;
import java.io.InputStream;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;
import com.example.capstone.reminder.domain.ReminderCriteria;
import com.example.capstone.reminder.domain.ReminderCriteriaConfig;

/**
 * 전에 배운 내용 알림의 기준 값(reminder/criteria.json)을 서버가 시작할 때 한 번 읽는다. 파일이 없거나 틀렸거나 서버가 옮기지 않은 경로를 켜면
 * 시작하지 않는다. 값의 정본은 AI experiments/reminder/configs/production.json이고 이 파일은 그 복사본이다.
 */
@Configuration
@EnableConfigurationProperties(ReminderSenseProperties.class)
public class ReminderCriteriaConfiguration {
    static final String RESOURCE = "/reminder/criteria.json";

    @Bean
    public ReminderCriteria reminderCriteria(ObjectMapper mapper) throws IOException {
        try (InputStream in = ReminderCriteriaConfiguration.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("전에 배운 내용 알림의 기준 파일이 없다: " + RESOURCE);
            }
            return new ReminderCriteria(ReminderCriteriaConfig.parse(mapper.readTree(in), mapper));
        }
    }
}
