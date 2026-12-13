# Verify a local Inquiry storage upgrade

The probe compiles a standalone Kotlin consumer against each older release AAR. It writes real Task records, a Conversation, Trace snapshots and File IDs through the public SDK. It kills the writer while the child Task is waiting, running a handler or generating a response. Separate candidate JVMs inspect the unchanged store, explicitly resume the Task and reopen the resulting records.

| Older revision | What the probe exercises |
| --- | --- |
| `8f16928527c3587d48c5c9bbf7e59f017cdd4fe4` | The writer predates execution checkpoints. A saved Approval remains readable. A handler that ran before its result could be written retains its call ID and Trace. Both Tasks report `RecoveryUnavailable` and their handlers stay idle on resume. |
| `978d1d4d438956d1c46418cbc04a82221812a887` | The writer has unversioned execution checkpoints. Resume renews Approval, preserves an interrupted effect, addresses missing models and tools, checks an expired File ID and honors revocation of a remembered approval. Resume retains the Trace ID when diagnostics are available and finishes with missing or unwritable diagnostics. A follow-up uses its own Trace under the original Conversation. |

Each source is a local `0.1.0-local` snapshot identified by its Git revision and release AAR hash. The candidate uses the same local version label. These are Windows JVM results. The Android SDK JAR supplies types, while the probe uses the JVM filesystem and a scripted model. Installed App upgrades, process behavior managed by Android, URI grants and previously published SDK versions require separate evidence.

## Run the probe

Use Python 3, JDK 21, an Android SDK platform JAR and the Gradle dependency cache used to build Inquiry. Build the candidate with `./gradlew :inquiry-core:assembleRelease`. Supply the archived release AARs, or build the same task at the exact earlier source revisions. The runner checks the archived SHA-256 values by default. For independently rebuilt AARs, verify the source revisions and pass their SHA-256 values via `--legacy-sha256` and `--recovery-sha256`.

```sh
python tests/storage-upgrade/run.py \
  --legacy-aar "$LEGACY_AAR" \
  --recovery-aar "$RECOVERY_AAR" \
  --candidate-aar "$CANDIDATE_AAR" \
  --candidate-revision "$CANDIDATE_REVISION" \
  --android-jar "$ANDROID_JAR" \
  --gradle-user-home "$GRADLE_USER_HOME" \
  --output "$UPGRADE_RESULTS"
```

Use a new results directory for each run. It contains the generated stores, commands and process logs. All Task, Conversation, file and Trace assertions use public APIs. The runner also checks that the inspection process leaves the store byte-for-byte intact.
