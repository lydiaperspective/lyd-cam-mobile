# Forgejo Actions (local runner)

Forgejo uses the three workflows in `.forgejo/workflows/`; GitHub continues using
its original `.github/workflows/`. These Forgejo builds are manual to avoid
automatically starting duplicate builds while GitHub remains the upstream.

1. Synchronize the Forgejo pull mirror (Settings → Repository → Mirror Settings),
   or pull the updated main branch into a normal Forgejo repository.
2. Enable Actions under Settings → Units → Overview. In Actions → Runners confirm
   that `forgejo-runner` is online and has the **ubuntu-latest** label (the name
   alone is not a label). An x86_64 Linux container label such as
   `ubuntu-latest:docker://ghcr.io/catthehacker/ubuntu:act-22.04` is suitable.
   Jobs need internet access, Node.js, git, bash, curl, unzip, Python 3 and access
   to the Forgejo URL from inside the runner/job container.
3. Run **Runner Test (Forgejo)** and then **Android CI (Forgejo)** from Actions.
   Debug APKs are downloadable as workflow artifacts; no secrets required.
4. Under Settings → Actions → Secrets add the original signing secrets:

   - ANDROID_KEYSTORE_BASE64 — original lyd-dev JKS encoded as base64
   - ANDROID_KEYSTORE_PASSWORD
   - ANDROID_KEY_PASSWORD
   - ANDROID_KEY_ALIAS — optional, defaults to lyd-dev

   The existing ANDROID_SIGNING_KEYSTORE_BASE64, ANDROID_SIGNING_STORE_PASSWORD,
   ANDROID_SIGNING_KEY_PASSWORD and ANDROID_SIGNING_KEY_ALIAS aliases also work.
   Never commit the keystore or secrets. Use only a trusted isolated runner and
   private repository for signing; don't allow untrusted PR jobs on that runner.
5. Run **Signed Android release (Forgejo)** from main, using a new semantic
   version or leaving the version blank to read release-version.txt. The job
   tests, lints, signs, verifies and uploads the APK and checksum. The original
   keystore and a sufficiently high version code preserve in-place updates.
6. By default publishing is disabled so a pull mirror can produce artifacts
   without writing back to GitHub. Select publish=yes only in a writable Forgejo
   repository with Releases enabled and a job token allowed to write releases.
   It creates a new release on this Forgejo instance, not GitHub, and refuses
   existing releases/tags. If publishing fails, the signed artifact remains
   downloadable. A draft left by an interrupted publication needs inspection.
   GitHub Obtainium URLs do not see these releases. Use a Forgejo-compatible
   Obtainium source at your Forgejo repo URL, or manually publish the APK to
   GitHub if you want to keep the existing source. No GitHub PAT is needed for
   the local builds.

Concurrent jobs are controlled by the runner's configured capacity and available
resources. If the Actions unit is unavailable on a pull mirror, use a normal
writable Forgejo clone for builds instead. Do not convert the mirror until you
understand that this stops automatic pull synchronization.
