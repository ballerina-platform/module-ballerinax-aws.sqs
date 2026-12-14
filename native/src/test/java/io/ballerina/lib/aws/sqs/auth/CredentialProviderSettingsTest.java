// Copyright (c) 2025 WSO2 LLC. (http://www.wso2.com).
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied.  See the License for the
// specific language governing permissions and limitations
// under the License.
package io.ballerina.lib.aws.sqs.auth;

import io.ballerina.lib.aws.ClientSettings;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Which settings the credential provider's STS/SSO clients get from `credentialProviderConfig`.
class CredentialProviderSettingsTest {

    private static BMap<BString, Object> map(Object... keyValues) {
        BMap<BString, Object> map = ValueCreator.createMapValue();
        for (int i = 0; i < keyValues.length; i += 2) {
            Object value = keyValues[i + 1];
            map.put(StringUtils.fromString((String) keyValues[i]),
                    value instanceof String s ? StringUtils.fromString(s) : value);
        }
        return map;
    }

    @Test
    void credentialProviderUsesTheConnectionSettingsWithoutAnOverride() {
        BMap<BString, Object> config = map("timeout", ValueCreator.createDecimalValue("20"));
        ClientSettings settings = ClientSettings.from(config);
        assertSame(settings, ConnectionConfig.credentialProviderSettings(config, settings));
    }

    @Test
    void credentialProviderUsesTheOverrideAsGiven() {
        BMap<BString, Object> config = map(
                "proxy", map("host", "service-proxy", "port", 3128L),
                "timeout", ValueCreator.createDecimalValue("20"),
                "credentialProviderConfig", map("timeout", ValueCreator.createDecimalValue("5")));
        String providerSettings = ConnectionConfig.credentialProviderSettings(config, ClientSettings.from(config))
                .toString();
        // No field-by-field merge: the connection's proxy is not carried over
        assertTrue(providerSettings.contains("proxy=null"), providerSettings);
        assertTrue(providerSettings.contains("timeout=PT5S"), providerSettings);
    }

    @Test
    void invalidCredentialProviderConfigIsRejected() {
        BMap<BString, Object> config = map("credentialProviderConfig",
                map("timeout", ValueCreator.createDecimalValue("0")));
        assertThrows(IllegalArgumentException.class,
                () -> ConnectionConfig.credentialProviderSettings(config, ClientSettings.NONE));
    }
}
