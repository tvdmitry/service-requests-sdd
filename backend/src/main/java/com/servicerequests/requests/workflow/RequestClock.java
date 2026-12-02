package com.servicerequests.requests.workflow;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class RequestClock {
  @Bean
  Clock businessClock() {
    return Clock.systemUTC();
  }
}
