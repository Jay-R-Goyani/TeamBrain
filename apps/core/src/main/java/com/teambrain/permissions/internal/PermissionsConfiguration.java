package com.teambrain.permissions.internal;

import com.teambrain.permissions.PermissionsProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

// scheduling for the invalidation retry, which must run even when connector syncing is off
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(PermissionsProperties.class)
class PermissionsConfiguration {
}
