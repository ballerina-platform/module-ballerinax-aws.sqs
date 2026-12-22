/*
 * Copyright (c) 2026, WSO2 LLC. (http://www.wso2.com).
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.lib.aws.sqs.listener;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// The client timeout bounds the socket read, so it has to exceed the long-poll wait time by a 1 second margin.
class PollingConfigTimeoutTest {

    private static final PollingConfig WAIT_20 = new PollingConfig(1.0, 20, 30);

    @Test
    void unsetTimeoutIsAccepted() {
        assertNull(WAIT_20.timeoutConflict(null));
    }

    @Test
    void timeoutAboveTheWaitTimeIsAccepted() {
        assertNull(WAIT_20.timeoutConflict(Duration.ofSeconds(21)));
        assertNull(WAIT_20.timeoutConflict(Duration.ofMillis(21001)));
        assertNull(WAIT_20.timeoutConflict(Duration.ofSeconds(25)));
    }

    @Test
    void timeoutLessThanTheMarginAboveTheWaitTimeIsRejected() {
        String conflict = WAIT_20.timeoutConflict(Duration.ofMillis(20500));
        assertNotNull(conflict);
        assertTrue(conflict.contains("at least 1 second more"), conflict);
        assertNotNull(WAIT_20.timeoutConflict(Duration.ofMillis(20100)));
        assertNotNull(WAIT_20.timeoutConflict(Duration.ofMillis(20999)));
    }

    @Test
    void timeoutEqualToTheWaitTimeIsRejected() {
        String conflict = WAIT_20.timeoutConflict(Duration.ofSeconds(20));
        assertNotNull(conflict);
        assertTrue(conflict.contains("'timeout'") && conflict.contains("'waitTime'"), conflict);
    }

    @Test
    void timeoutBelowTheWaitTimeIsRejected() {
        assertNotNull(WAIT_20.timeoutConflict(Duration.ofSeconds(5)));
    }

    @Test
    void zeroWaitTimeStillNeedsTheMargin() {
        assertNull(new PollingConfig(1.0, 0, 30).timeoutConflict(Duration.ofSeconds(1)));
        assertNotNull(new PollingConfig(1.0, 0, 30).timeoutConflict(Duration.ofMillis(999)));
    }
}
