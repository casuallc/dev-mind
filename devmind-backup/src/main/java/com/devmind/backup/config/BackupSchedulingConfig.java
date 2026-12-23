package com.devmind.backup.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * CAP-125：备份调度需要 @Scheduled；独立配置类不侵启动类（多模块重复 @EnableScheduling 幂等，
 * 同 AgentSchedulingConfig 先例）。
 */
@Configuration
@EnableScheduling
public class BackupSchedulingConfig {
}
