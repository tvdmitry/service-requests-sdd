package com.servicerequests.demo;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnNotWebApplication;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("demo & demo-seed")
@ConditionalOnNotWebApplication
class DemoSeedCommand implements ApplicationRunner {
  private static final Logger LOG = LoggerFactory.getLogger(DemoSeedCommand.class);
  private final DemoSeed seed;

  DemoSeedCommand(DemoSeed seed) {
    this.seed = seed;
  }

  @Override
  public void run(ApplicationArguments arguments) {
    LOG.info(seed.load() ? "Demo dataset installed" : "Demo dataset already installed");
  }
}
