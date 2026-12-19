# Change Log
This file contains all the notable changes done to the Ballerina AWS SQS package through the releases.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/), and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

### Added
- Distributed tracing and the `event_*` metrics of the Observability Standard for Event Integrations, for the
  client and the listener. They are recorded when observability is enabled and change nothing otherwise.
  - Metrics: `event_total` (published, received and settled messages, with their outcome),
    `event_bytes_transferred_total`, `event_inprogress` (messages received and not yet deleted or returned),
    `event_links_active` and `event_internal_operation_duration_seconds` (the listener's polls and auto-deletes).
    `deleteMessage` settles a message as `accepted`, `changeMessageVisibility` to zero as `released`, and a message
    whose visibility timeout lapses, or whose receipt handle is no longer valid, as `released` with reason
    `lock_lost`.
  - Tracing: the trace context is sent in the `traceparent`, `tracestate` and `baggage` String message attributes,
    unless the application set a `traceparent` of its own, or adding them would exceed the ten attributes or the
    1 MiB message (and batch) size SQS allows. A message a queue rejects as too large only because of the trace
    context is sent again without it. A listener handler span continues the trace of the message it handles;
    client receive and settlement spans link to the spans that sent and received the messages, and carry the
    outcome the settlement actually had; the listener's auto-delete has a span of its own,
    `ballerinax/aws.sqs/Listener:delete`. The parent of a handler span comes from the message attributes, so it
    records what the publisher sent, not an authenticated relationship: on a queue shared with less-trusted
    publishers, treat it as a hint, not as provenance.
  - The runtime's own client and handler metrics carry the `module`, `protocol`, `type`, `destination.template`
    and `host` tags.

### Changed
- The package is built with Ballerina 2201.14.2 (Swan Lake Update 14.2) and Java 25. Span links need this
  distribution. With the new distribution the `ballerinax/aws` dependency resolves to 1.2.2 (was 1.0.2).
- The package is built with `observabilityIncluded = true`, so the observability modules are packed with it.
- With tracing enabled, receives also ask SQS for the trace context message attributes. Attributes the
  application did not ask for are removed before the messages are returned, and `md5OfMessageAttributes` is
  computed again over the attributes that remain, so the messages are the same as without tracing. A receive
  that asks for `All` attributes does get the trace context attributes a traced sender added.
- A message received by `receiveMessage` without a `visibilityTimeout` keeps the queue's own visibility timeout,
  which the connector does not know. Such messages are not counted in `event_inprogress`, and their visibility
  lapse is not counted as `released` / `lock_lost`; they are tracked only to link their settlement spans, and their
  deletes are still counted. Pass `visibilityTimeout` to `receiveMessage` for `event_inprogress` to include them.
  The listener always sets a visibility timeout, so its messages are always counted.
- When SQS rejects a message as too large only because of the trace context, for example on a queue with a smaller
  `MaximumMessageSize`, the message (or the rejected batch entries) is sent again without it. The attributes digest
  returned for a send covers the application's attributes only.
- Each client and listener tracks up to 10,000 received messages that are not yet settled. Beyond that, further
  messages are left out of `event_inprogress` and their settlement spans have no links (their settlement is still
  counted); a warning is logged the first time this happens.

## [5.0.0] - 2026-07-29

This release revamps the connector's authentication and region configuration to use the shared
[`ballerinax/aws`](https://github.com/ballerina-platform/module-ballerinax-aws) package, so that all AWS
connectors share a single, consistent credential model.
([Revamp Connector Authentication Flow](https://github.com/wso2-enterprise/integration-engineering/issues/2091))

It contains breaking changes. See the "Migrating from 4.x" section below.

### Changed
- **[Breaking]** Authentication configuration is now sourced from `ballerinax/aws.auth` instead of being
  defined locally by this package. The `ConnectionConfig.auth` field type changed from
  `StaticAuthConfig|ProfileAuthConfig|DEFAULT_CREDENTIALS` to `auth:AuthConfig`. This is a widening — every
  4.x credential source remains supported, with four new ones added.
- **[Breaking]** The `ConnectionConfig.region` field type changed from `sqs:Region` to `aws:Region|string`.
  The `string` alternative allows regions that are not yet present in the `aws:Region` enum to be supplied
  directly.
- **[Breaking]** The detail type of `sqs:Error` changed from `sqs:ErrorDetails` to `aws:ErrorDetails`, so that
  all AWS connectors report failures through a single, shared error detail record. The two records have identical fields,
  with `aws:ErrorDetails` additionally including the optional `requestId` field, so field access on the value
  returned by `error.detail()` continues to work unchanged —
  only explicit `sqs:ErrorDetails` type references need updating.

### Removed
- **[Breaking]** `sqs:StaticAuthConfig`, `sqs:ProfileAuthConfig` and `sqs:DEFAULT_CREDENTIALS` have been
  removed in favour of the `ballerinax/aws.auth` equivalents. The replacement records are structurally
  identical to the ones they replace, so inline record literals continue to work unchanged — only explicit
  type references need updating.
- **[Breaking]** `sqs:ErrorDetails` has been removed in favour of `aws:ErrorDetails`. The replacement record
  is structurally identical to the one it replaces.
- **[Breaking]** The `sqs:Region` enum has been removed in favour of `aws:Region`.

### Added
- Support for four additional AWS credential sources, available through `auth:AuthConfig`:
  - `auth:AssumeRoleConfig` — temporary credentials obtained by assuming an IAM role via AWS STS.
  - `auth:WebIdentityConfig` — web identity (OIDC) federation, including IAM Roles for Service Accounts (IRSA).
  - `auth:SsoAuthConfig` — AWS IAM Identity Center (SSO).
  - `auth:ProcessAuthConfig` — credentials sourced from an external credential process.
- A new optional `ConnectionConfig.endpoint` field of type `aws:EndpointConfig`, for selecting FIPS or
  dualstack endpoint variants and for overriding the endpoint entirely (for example, LocalStack or VPC
  interface endpoints).
- A new optional `requestId` field on `aws:ErrorDetails`, carrying the AWS request ID of the failed call to
  simplify support escalations.
- New `aws:Region` members not present in the former `sqs:Region` enum: `AP_EAST_2`, `AP_SOUTHEAST_5`,
  `AP_SOUTHEAST_7` and `MX_CENTRAL_1`.

### Migrating from 4.x

Add an `import ballerinax/aws;` alongside the existing SQS import, and qualify region members with `aws:`
rather than `sqs:`. Authentication record literals do not need to change:

```ballerina
// 4.x
import ballerinax/aws.sqs;

sqs:ConnectionConfig config = {
    region: sqs:US_EAST_1,
    auth: {accessKeyId, secretAccessKey}
};
```

```ballerina
// 5.0.0
import ballerinax/aws;
import ballerinax/aws.sqs;

sqs:ConnectionConfig config = {
    region: aws:US_EAST_1,
    auth: {accessKeyId, secretAccessKey}
};
```

Code that referred to the removed types by name must be updated to the `ballerinax/aws.auth` equivalents:

```ballerina
// 4.x
sqs:StaticAuthConfig authConfig = {accessKeyId, secretAccessKey};
sqs:ProfileAuthConfig authConfig = {profileName: "dev"};
sqs:ConnectionConfig config = {region: sqs:US_EAST_1, auth: sqs:DEFAULT_CREDENTIALS};
```

```ballerina
// 5.0.0
import ballerinax/aws.auth;

auth:StaticAuthConfig authConfig = {accessKeyId, secretAccessKey};
auth:ProfileAuthConfig authConfig = {profileName: "dev"};
sqs:ConnectionConfig config = {region: aws:US_EAST_1, auth: auth:DEFAULT_CREDENTIALS};
```

Code that named `sqs:ErrorDetails` when inspecting an error must use `aws:ErrorDetails` instead. Field
access is unchanged:

```ballerina
// 4.x
if result is sqs:Error {
    sqs:ErrorDetails details = result.detail();
    io:println(details.errorCode);
}
```

```ballerina
// 5.0.0
if result is sqs:Error {
    aws:ErrorDetails details = result.detail();
    io:println(details.errorCode);
}
```

## [4.1.0] - 2026-02-26

### Added
- [Support default credential login for the AWS SQS connector](https://github.com/wso2-enterprise/wso2-integration-internal/issues/4608)
