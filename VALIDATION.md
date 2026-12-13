# Validation operations

Run changed-area checks in the Development VM before requesting an independent gate. A direct local process, a self-hosted Actions job and a GitHub-hosted job are three different execution paths. Check existing runs by full revision, workflow, event, scope, toolchain, environment and current policy. Follow a matching in-flight run. Record the reason before repeating a completed run. Never infer release authorization from a local result or a recovered artifact.

Use isolated fixtures and local containers. Use real providers only for provider-specific acceptance. Record task, operator, revision, trigger, runner, elapsed time, test outcome, evidence outcome, external units and invoice source. Use UNKNOWN for missing evidence. Keep raw logs and credentials out of Git. Preserve restore copies and nonpublic Production. Do not move missing capabilities to the physical host or Production.

Use Development debug unit tests in the VM with JDK 21, Gradle 8.13, --offline --no-daemon --max-workers=2 --no-parallel :app:testDevelopmentDebugUnitTest --rerun. For APKs use the existing protected signing procedure only. An emulator or approved test device remains necessary for UI acceptance. Never expose the private account inventory here.
