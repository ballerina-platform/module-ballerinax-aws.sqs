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

module io.ballerina.stdlib.java.aws.sqs {
    requires io.ballerina.lib.aws.auth;
    requires software.amazon.awssdk.services.sqs;
    requires software.amazon.awssdk.auth;
    requires software.amazon.awssdk.http;
    requires software.amazon.awssdk.regions;
    requires software.amazon.awssdk.awscore;
    requires transitive io.ballerina.runtime;
    requires software.amazon.awssdk.core;
    requires software.amazon.awssdk.endpoints;
    requires org.slf4j;
    // Provided by the Ballerina runtime, which bundles the OpenTelemetry API
    requires static io.opentelemetry.api;

    exports io.ballerina.lib.aws.sqs;
}
