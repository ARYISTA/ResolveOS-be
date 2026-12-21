package com.resolvos.common.config;

import org.springframework.boot.context.event.ApplicationStartingEvent;
import org.springframework.context.ApplicationListener;

import java.util.TimeZone;

/**
 * Runs the application in UTC on every computer. The PostgreSQL driver sends the JVM's default zone with
 * each new connection, and some of the names Java uses on Windows are obsolete ones that PostgreSQL may
 * refuse (India is "Asia/Calcutta"), so the application could not start there. Code that needs local dates
 * names its zone. Registered in META-INF/spring.factories, because it must run before the first connection.
 */
public class UtcTimeZone implements ApplicationListener<ApplicationStartingEvent> {

    @Override
    public void onApplicationEvent(ApplicationStartingEvent event) {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }
}
