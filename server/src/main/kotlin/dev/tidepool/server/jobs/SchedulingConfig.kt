package dev.tidepool.server.jobs

import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling

/** Turns on `@Scheduled` (job polling now; the TTL reaper and off-hours scheduler later). */
@Configuration
@EnableScheduling
class SchedulingConfig
