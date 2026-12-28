/*
 *  BEGIN_COPYRIGHT
 *
 *  Copyright (C) 2011-2013 deCODE genetics Inc.
 *  Copyright (C) 2013-2019 WuXi NextCode Inc.
 *  All Rights Reserved.
 *
 *  GORpipe is free software: you can redistribute it and/or modify
 *  it under the terms of the AFFERO GNU General Public License as published by
 *  the Free Software Foundation.
 *
 *  GORpipe is distributed "AS-IS" AND WITHOUT ANY WARRANTY OF ANY KIND,
 *  INCLUDING ANY IMPLIED WARRANTY OF MERCHANTABILITY,
 *  NON-INFRINGEMENT, OR FITNESS FOR A PARTICULAR PURPOSE. See
 *  the AFFERO GNU General Public License for the complete license terms.
 *
 *  You should have received a copy of the AFFERO GNU General Public License
 *  along with GORpipe.  If not, see <http://www.gnu.org/licenses/agpl-3.0.html>
 *
 *  END_COPYRIGHT
 */

package org.gorpipe.base.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.aeonbits.owner.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * ConfigManager must never write config values to the log: the config maps include System.getenv() and
 * System.getProperties(), which hold credentials (ENGKNOW-4387).
 * <p>
 * Assertion messages deliberately do not include the captured log output, since on failure that output
 * could contain the environment of the machine running the test.
 */
public class UTestConfigManagerLogging {

    private static final String SYSPROP_KEY = "gor.test.configmanager.logging.secret";

    interface LoggingTestConfig extends Config {
        @Key("gor.test.configmanager.logging.value")
        @DefaultValue("default")
        String value();
    }

    private final String syspropSentinel = "sysprop-sentinel-" + UUID.randomUUID();
    private final String mapSentinel = "map-sentinel-" + UUID.randomUUID();

    private Logger logger;
    private Level previousLevel;
    private boolean previousAdditive;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void setUp() {
        System.setProperty(SYSPROP_KEY, syspropSentinel);

        logger = (Logger) LoggerFactory.getLogger(ConfigManager.class);
        previousLevel = logger.getLevel();
        previousAdditive = logger.isAdditive();
        // Force TRACE so the test is not vacuous under the INFO/WARN test logback config, and stop the events
        // from reaching the console appenders, where a failing run would print the environment into test output.
        logger.setLevel(Level.TRACE);
        logger.setAdditive(false);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @After
    public void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previousLevel);
        logger.setAdditive(previousAdditive);
        System.clearProperty(SYSPROP_KEY);
    }

    @Test
    public void createConfigDoesNotLogConfigValues() {
        ConfigManager.createConfig(LoggingTestConfig.class, Map.of("some.secret", mapSentinel), System.getProperties());

        assertLoggedCreateConfig();
        assertNoSentinelLogged();
    }

    @Test
    public void createPrefixConfigDoesNotLogSystemPropertiesOrEnvironment() {
        ConfigManager.createPrefixConfig("configmanagerloggingtest", LoggingTestConfig.class,
                Map.of("some.secret", mapSentinel));

        assertLoggedCreateConfig();
        assertNoSentinelLogged();
        for (Map.Entry<String, String> env : System.getenv().entrySet()) {
            String value = env.getValue();
            // Short values (e.g. "1", "true") can appear in any message by chance, and paths such as PWD are
            // legitimately logged as the config root; only check other distinctive values.
            if (value != null && value.length() >= 12 && !new java.io.File(value).exists()) {
                assertFalse("An environment variable value was written to the log (" + env.getKey() + ")",
                        anyMessageContains(value));
            }
        }
    }

    private void assertLoggedCreateConfig() {
        assertTrue("Expected a createConfig debug message naming the config class",
                appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains(LoggingTestConfig.class.getName())));
    }

    private void assertNoSentinelLogged() {
        assertFalse("A system property value was written to the log", anyMessageContains(syspropSentinel));
        assertFalse("A config map value was written to the log", anyMessageContains(mapSentinel));
    }

    private boolean anyMessageContains(String value) {
        return appender.list.stream().anyMatch(e -> e.getFormattedMessage().contains(value));
    }
}
