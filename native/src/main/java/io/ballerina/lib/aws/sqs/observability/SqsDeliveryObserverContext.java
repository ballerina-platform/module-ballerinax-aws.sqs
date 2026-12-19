// Copyright (c) 2026 WSO2 LLC. (http://www.wso2.com).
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

package io.ballerina.lib.aws.sqs.observability;

import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.Map;

/**
 * Observer context of a listener handler run. It makes the handler span a child of the span that sent the message,
 * and tags the span with the message when the runtime attaches it.
 *
 * @since 5.1.0
 */
class SqsDeliveryObserverContext extends ObserverContext {

    private static final Logger log = LoggerFactory.getLogger(SqsDeliveryObserverContext.class);

    private final Map<String, String> spanTags;

    SqsDeliveryObserverContext(SqsEventObserver observer, String destination, Message message) {
        this.spanTags = SqsTracingUtil.standardSpanTags(observer, destination);
        if (message == null) {
            return;
        }
        spanTags.putAll(SqsTracingUtil.deliveryTags(message));
        Map<String, String> traceContext = SqsTracingUtil.traceContextOf(message);
        if (!traceContext.isEmpty()) {
            addProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES, traceContext);
        }
    }

    Map<String, String> getSpanTags() {
        return spanTags;
    }

    @Override
    public void setSpan(BSpan span) {
        super.setSpan(span);
        if (span == null) {
            return;
        }
        try {
            span.addTags(spanTags);
        } catch (Throwable t) {
            log.debug("Failed to tag an Amazon SQS handler span", t);
        }
    }
}
