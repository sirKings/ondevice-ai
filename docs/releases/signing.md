# Maven release signing

Maven Central requires OpenPGP signatures for published library artifacts. A
consumer can verify those signatures against the maintainer's public key. This
is separate from Android or Apple application signing: developers sign their
apps with their own credentials. Building this repository or using its libraries
requires no access to the maintainer's private release key. The private key is never
shipped in an SDK, sample or repository. Apple sample signing remains LENCE LTD.

This workflow covers local preparation and verification. It does not upload a
key, request a publisher token, publish a package or approve a release.

## Create the maintainer key locally

The selected public identity is `sirKings`, with no email address. The initial
supported profile is a version 4 RSA primary key with certification and signing
usage, at least 3,072 bits and a finite future expiry. The setup command requests
RSA 3,072 and a one-year expiry. This conservative primary-key profile follows
[Sonatype's current signing guidance](https://central.sonatype.org/publish/requirements/gpg/).
It is a local compatibility choice; Central acceptance still requires a later
deployment validation.

From the repository root, review the public parameters without writing a key:

```sh
python3 validation/releases/create_key.py plan \
  --home "$HOME/.ondevice-ai-release-signing"
```

Run creation yourself in a Terminal on your Mac:

```sh
python3 validation/releases/create_key.py create \
  --home "$HOME/.ondevice-ai-release-signing"
```

Enter a strong, nonempty passphrase into GnuPG's Pinentry prompt. Cancel creation
if you cannot set one; the helper cannot prove passphrase protection from GPG's
exit code. For this local creation command, keep the passphrase out of chat,
command arguments, source code and environment variables. The helper accepts no
passphrase argument. It requires an interactive terminal and a new, private
directory outside source trees, under an existing parent owned by you. It rejects
existing homes, symlink paths and writable shared parents. It
does not change the default GPG keyring. An interrupted generation leaves its
home intact because it may already contain a key and revocation certificate.
Review that home locally before retrying; do not delete it automatically.

A successful process exit is not yet a verified production key or permission to
sign. Next inspect only the public key, record its complete primary fingerprint,
and export its **public certificate** for the checks below. Do not export a
private key into this repository. GnuPG's
[key-management documentation](https://www.gnupg.org/documentation/manuals/gnupg/OpenPGP-Key-Management.html)
describes key expiry and the automatically generated revocation certificate.
Make an encrypted offline backup of the private key and keep the revocation
certificate separately protected before relying on the key for a release.

Public-key distribution is a separate, explicit step. A public certificate
exposes its user ID and fingerprint; a keyserver upload can be retained by
others. A name-only user ID also needs a compatible distribution route. Do not
assume that a certificate can be removed after publication. Keyserver discovery
and Central acceptance have not been established by these local commands.

## Verified public key — 8 December 2026

After the maintainer reported local creation complete, the actual public
certificate passed the existing offline profile/self-certification checks:

- User ID: `sirKings`, with no email address.
- RSA primary: 3,072 bits, certification and signing usage, no subkeys.
- Full primary fingerprint: `0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8`.
- Expiry: 8 December 2027 (UTC).

The [public-key receipt](../../validation/releases/results/2026-12-08/release-key.json)
binds the certificate digest to new `build/central-signing-workspace-02`. Its
581 payloads and 2,324 checksum sidecars match the unchanged unsigned review;
all 581 detached signatures remain missing. The unpinned workspace remains
historical evidence. Public-certificate checks copied only the dedicated public
keyring into a temporary isolated home; no private-key files or passphrase were
read, and the source public keyring was unchanged.

Backup/recovery, passphrase protection and private-key possession have not been
verified by these public checks. At this public-key check, CI still ran
validation/builds only. The subsequent [manual CI signing workflow](ci-signing.md)
is now prepared locally with candidate/provenance checks, an isolated in-memory
signer and complete public signature verification. A later
[metadata-only check](../../validation/releases/results/2026-12-08/signing-secrets.json)
confirmed both protected signing-secret names and the `main` restriction. Their
values and a hosted real-key signing run remain unverified. The signing
key/passphrase and the Sonatype publisher token have separate roles.
In CI, the signing job will receive credentials through the protected secret
mechanism. Local creation continues to use Pinentry. No CI secrets, private-key
export, keyserver upload or release publication occurred in this check.

## Public certificate distribution — 10 December 2026

The committed public certificate was uploaded to `keyserver.ubuntu.com`, then
retrieved independently over HTTPS and checked against the full pinned primary
fingerprint. The
[preparation receipt](../../validation/releases/results/2026-12-10/central-upload-preparation.json)
records the certificate and tool bindings. Only the already-public certificate
was handled; no private key or passphrase was accessed. This establishes public
key discovery on that server, not real artifact signing or Central acceptance.

## Freeze the signing inputs

Start with the previously checked [unsigned review](unsigned-review.md), and
choose a new ignored output directory:

```sh
python3 validation/releases/signing_workspace.py prepare \
  --review-directory build/central-unsigned-review-02 \
  --output build/central-signing-next

python3 validation/releases/signing_workspace.py check \
  --directory build/central-signing-next
```

The workspace holds an exact copy of the three unsigned evidence files and an
extracted Maven repository. Its manifest records each payload's size, digest
and expected detached-signature path. It reuses the unsigned review audit;
source reviews and stages stay unchanged. All upload, publication and signature
verification controls remain false.

Once a full primary fingerprint has been reviewed, prepare a new workspace with
`--expected-primary-fingerprint FULL_PRIMARY_FINGERPRINT` added to preparation.
Merely finding an `.asc` file does not verify
a signature. Pending-signature inventory is an explicit check mode and cannot
make the workspace upload-ready.

## Verify public material offline

The verifier uses an explicitly supplied public certificate, a pinned complete
primary fingerprint, and the frozen payload digests. It uses a temporary GPG
home with automatic network lookup disabled and an explicitly selected public
keyring. A bounded public-packet check rejects private-key material before any
temporary certificate or keyring is written. GPG performs cryptographic
verification; the Python tools do not implement cryptography.

Inspect an explicitly exported public certificate using its complete fingerprint:

```sh
python3 validation/releases/verify_signatures.py inspect-key \
  --public-key PUBLIC_CERTIFICATE.asc \
  --expected-primary-fingerprint FULL_PRIMARY_FINGERPRINT
```

After a signature has been produced separately, verify one selected payload:

```sh
python3 validation/releases/verify_signatures.py verify-one \
  --workspace build/central-signing-next \
  --payload io/github/sirkings/ondeviceai/core/0.1.0-alpha1/core-0.1.0-alpha1.pom \
  --public-key PUBLIC_CERTIFICATE.asc \
  --expected-primary-fingerprint FULL_PRIMARY_FINGERPRINT
```

The certificate and fingerprint names above are placeholders. `verify-one`
checks one planned payload against the workspace before and after verification;
it does not declare that every artifact is signed. GnuPG 2.4 or newer with the
required isolation/status features is needed; the local tested version is 2.5.20.

For a complete signed workspace use `verify-all` instead of `verify-one`, omitting
`--payload`. It requires the exact complete signature inventory, uses one public
keyring, and checks the whole workspace before and after verification. Certificate
and signature lifetimes must still be valid at completion. A complete signature
pass keeps publication and upload-readiness controls false.

The first supported path accepts signatures made by the RSA primary key with
SHA-256, SHA-384 or SHA-512. It checks current key expiry, revocation information
present in the supplied certificate and signature validity. It does not establish
that the offline certificate includes every newer revocation or update.

GPG status records and full fingerprints matter: a successful exit code or a
human-readable “good signature” line alone is insufficient. In particular,
[GPG documents that `gpgv` does not check expired or revoked keys](https://www.gnupg.org/documentation/manuals/gnupg/gpgv.html).
The local verifier therefore uses GPG's key and signature status checks as well.

## Assemble the signed Central deployment ZIP

After the protected signer has produced the real candidate, prepare a separate
upload review directory:

```sh
python3 validation/releases/signed_bundle.py prepare \
  --workspace build/release-signing-output/workspace \
  --public-key validation/releases/keys/sirkings.asc \
  --expected-primary-fingerprint 0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8 \
  --output build/central-upload-review-01

python3 validation/releases/signed_bundle.py check \
  --directory build/central-upload-review-01 \
  --workspace build/release-signing-output/workspace \
  --public-key validation/releases/keys/sirkings.asc \
  --expected-primary-fingerprint 0D8D02AEC66DDFAE6FC4555AA6D356AE5677F8F8
```

Both operations verify every expected signature and the unchanged workspace.
`central-upload.zip` contains only the exact Maven-layout payloads, checksum
sidecars and detached signatures, without a `repository/` prefix. Evidence,
workspace metadata, candidate plans and credentials stay outside the upload ZIP.
The separate `plan.json` binds every member and the complete archive digest.

The tool creates new local output only. It neither signs nor uploads, and its
publication controls remain false. Upload the reviewed ZIP through the
[Central Portal](https://central.sonatype.org/publish/publish-portal-upload/),
inspect validation results, and publish only the approved exact deployment.
The API alternative uses `USER_MANAGED` validation before publication; it needs
separate publisher credentials and is not configured by this assembler.

All expected payload signatures must pass against unchanged workspace inputs.
That result would establish local signature consistency, not legal clearance,
namespace ownership, approved public exposure, keyserver availability or Central
acceptance. Publisher transport, complete notice/source review and final release
approval remain separate gates.
