# Source context and revision ownership

ATT #449 owns the Server's approved execution. Drafts created by RUN, DEBUG,
Quick Load and Advanced Load retain the approved execution inputs, the safe
retained JobExecutionSpec when replay retention is permitted, and a
SourceContext. The draft remains bound to its requesting principal and expiry.
The context records the trusted registry binding, exact Package and Central
Runtime Config revision IDs, selected environment, Engine build and schema.
Validation uses one pinned Package root and one pinned Config root. Submission
checks that its pins and runtime identity still match the approval.

Use the scoped PACKAGE_SOURCE and CONFIG_SOURCE RevisionIdentity values as the
reference keys. Their revision tokens are opaque. A tree integrity digest
verifies bytes at a storage trust boundary. Dependency fingerprints describe
selected dependency content and the existing execution revision digest binds
source, configuration, environment and Engine schema. These digests have
different purposes from the opaque revision tokens. Keep the existing DTO
aliases and archive provenance. Host roots are transport details. Explicit
external file inputs and live external systems remain subject to existing
policy and are outside source revision retention.

Eligible drafts also keep a private execution fingerprint for admission reuse.
It combines the canonical normalized selection and inputs with the logical
Package and Config content digests, environment, Engine and schema identities,
and a digest of the selected dependency records. Dependency record order and
JSON object key order do not affect it. Authored paths and ordered selections
remain part of the logical inputs. The fingerprint stays in the owner-bound
draft and does not enter persisted specs, public aliases, or archive metadata.
Sensitive drafts use the existing admission capture path. Reuse also requires
the exact scoped revisions, current authorization, and integrity checks.

## Handoff to #450

Acquire active or exact scoped revisions as a pair. Return the exact roots and
a reference handle that protects both while a reader validates. Validation
runs on the acquired roots outside the publication critical section. A live
draft takes ownership of its exact pair. At admission, check the existing
freshness and authorization rules and persist accepted Job ownership before
releasing draft ownership. Admission, publication and GC must coordinate at
that boundary. Failed or cancelled acceptance must preserve or release only
the appropriate owner's reference.

#450 owns durable handles and recovery, including the cross-process boundary.
It must preserve references across restart, reconcile legacy archive owners
and retain conservatively when ownership is uncertain. Missing or corrupt
exact revisions must fail without selecting another revision. In this stage
the existing archive adapter continues to carry the selected dependency
closure and compiled File Expression plans to the Worker.
