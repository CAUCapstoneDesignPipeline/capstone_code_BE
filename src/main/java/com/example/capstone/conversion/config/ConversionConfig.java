package com.example.capstone.conversion.config;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
@Configuration
@EnableConfigurationProperties({ConversionProperties.class,HandwritingProperties.class})
public class ConversionConfig { }
