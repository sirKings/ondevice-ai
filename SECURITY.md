# Security policy

This is an experimental SDK. The first published version is `0.1.0-alpha1`;
report the exact affected version or source commit. Fixes target the current
development branch and subsequent releases; no backport or response-time
commitment is made for alpha versions.

Report vulnerabilities privately through
[GitHub's vulnerability-reporting form](https://github.com/sirKings/ondevice-ai/security/advisories/new),
maintained by `sirKings`. Do not disclose exploitable vulnerabilities, credentials
or private data in public issues, pull requests or discussions. If the form is
unavailable, request a private contact route without including vulnerability
details.

Private reporting was enabled and read back on 10 December 2026. The signed-out
reporting entry point was observed; authenticated non-admin submission and
end-to-end notification delivery remain untested. Existing notification
preferences were preserved at the maintainer's request; notification readiness
remains unverified. The
[transition record](docs/releases/security-reporting-transition.md) distinguishes
these checks. No personal email or response-time SLA is published by this policy.

Reports should identify the affected version, prerequisites, minimal reproduction,
and impact using synthetic data. Never include real API keys, private documents,
or model inputs belonging to other people.

The shared runtime defaults to on-device-only execution. Explicit provider
allowlists apply before remote status or token-counting operations. Apple PCC is
a remote destination. This protects calls made through the router; a provider
implementation remains trusted code and must accurately declare its destination.

The optional Gemini HTTP adapter requires an application-owned authenticated HTTPS
proxy. The proxy retains Google credentials and enforces authorization, quotas,
and the configured model policy. Injected HTTP clients/plugins are trusted host
code; they must not log private request bodies, credentials, or model output.
Redirects and built-in automatic request retries are disabled by the adapter.

App-managed model downloads require an explicit call and a trusted application
manifest. The model store verifies size and SHA-256 before atomic installation,
disables redirects, and expects an app-private directory with one store owner.
Verification establishes correspondence to the manifest, not model safety or
permission to redistribute weights. Encryption, keys, backups, retention, and
coordination with loaded native models remain application responsibilities.

Native inference runtimes are trusted dependencies and may emit SDK-owned
diagnostics. Review their logging configuration before handling private inputs.
The downloaded-model bindings expose fixed failure categories and do not forward
native diagnostic strings, model paths, or prompts in domain failures.

Structured output is validated before deserialization. Its bounded reader rejects
duplicate keys and malformed syntax; repair never invents missing values. Bounded
self-corrections remain on the original provider and preserve routing permissions.
Output failure descriptions omit generated values and unknown property names.
Application serializers and validation predicates remain trusted code, and schema
conformance does not establish factual correctness or application authorization.

Native-required requests use a closed schema vocabulary and explicit compatibility
checks after privacy authorization. Unsupported constraints never become plain-text
requests implicitly. Native output is still untrusted and validated before typed
success; incomplete Apple previews and unsafe numerical ranges are not accepted
as proof of a valid completed result.

Optional SQLDelight modules provide persistent conversation and vector stores.
Applications own their database files, driver lifecycle, access controls,
encryption, backup exclusions, retention and deletion. Loading a storage module
does not establish a privacy policy or encrypt stored data. No analytics exporter
or trained model weights are bundled with the library; explicit model-validation
preparation is separate from ordinary builds.

Review applicable OWASP MASVS/MASTG controls for the actual application and its
chosen providers, local storage and remote services. Shared unit-test coverage
and scoped debug device receipts do not establish security or regulatory
compliance. The project remains experimental; only the current development
branch is supported, and no published-version support window is promised yet.

Publishing this policy file does not activate GitHub's reporting setting or prove
notification delivery. The alpha requires an enabled private disclosure route
with a verified public entry point. GitHub private vulnerability reporting is
enabled and its public entry point has been observed. Authenticated non-admin
submission and end-to-end notification delivery remain untested; the maintainer
chose to preserve existing notification preferences. No response SLA is promised.
