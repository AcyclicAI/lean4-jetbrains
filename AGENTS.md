# Lean 4 for JetBrains

This Gradle project builds the `plugin.lean` IDE plugin for editing Lean 4 and working with Lake projects. It combines JetBrains LSP support with Lean-specific proof tooling, a JCEF InfoView, Unicode input, and elan toolchain management. See [README.md](README.md) for the user-facing workflows and supported IDEs.

## Working conventions

- Verify and commit each self-contained improvement in Git as soon as it is complete, including documentation changes. Review the diff and include only your own changes for that improvement. Preserve unrelated staged and unstaged work.
- When comparing versions or implementations, put every relevant difference in the comparison table. Identify which component owns each behavior and show explicitly where the behavior is the same. Limit claims to the versions checked.
- Separate verified findings from open questions. Put outstanding verification under a dedicated `TODO` heading with an unchecked item for each test and the result to look for.

## Repository map

| Path | Responsibility |
| --- | --- |
| [Root project](build.gradle.kts) | Packages the plugin and its modules, configures the IDE sandbox and verifier, and runs the assembled-plugin tests under [src/test](src/test). [META-INF/plugin.xml](src/main/resources/META-INF/plugin.xml) declares the plugin ID and content modules. |
| [shared/](shared) | Kotlin code used on both sides of a split IDE, including the Lean file type, lexer and editor support, Unicode input, colors, and serializable RPC interfaces and payloads. |
| [backend/](backend) | Kotlin code that runs on the project host. Owns Lean server integration, diagnostics and proof data, toolchain resolution, Lake commands and project creation, and dependency source roots. Implements the shared RPC interfaces. |
| [frontend/](frontend) | Kotlin code that runs on the IDE client. Owns the Lean tool window, JCEF host, settings UI, editor actions, module browser, and Loogle search. |
| [tooling/](tooling) | IntelliJ-independent Scala 3 library with Java-facing types. Contains elan and Lake workspace logic, project generation, LSP stream observation, and the highlighting build cache. |
| [infoview/](infoview) | TypeScript editor host in `src/`, web assets in `public/`, and the vendored Lean InfoView renderer in `renderer/`. [NOTICE.txt](infoview/licenses/NOTICE.txt) records the upstream revision and local changes. |
| [semantic-highlighting/](semantic-highlighting) | Lean/Lake source for the optional richer semantic token provider. Gradle packages the source, and the backend builds and load-tests it with the selected Lean toolchain at runtime. |

The module descriptors live under each Kotlin module’s `src/main/resources` directory. Register a new extension, action, or XML-declared service in the descriptor for the side that implements it.

## Implementation boundaries

- Keep filesystem access for project-host paths and Lean, elan, and Lake process execution in the backend. Use the [shared RPC interfaces](shared/src/main/kotlin/plugin/lean/rpc) from the frontend and register implementations with `BackendLeanApiProvider`. Follow existing use of `ProjectId` and virtual-file RPC IDs, and use `LeanRpcResult` for expected failures in APIs that follow that pattern.
- [LeanLspProjectService](backend/src/main/kotlin/plugin/lean/lsp/LeanLspProjectService.kt) uses `LeanWorkspace` to find the nearest Lake or `lean-toolchain` boundary for project files. Discovered library sources use their owning workspace. Lake workspaces launch `lake serve` and standalone workspaces launch `lean --server`. Preserve nested workspace routing and unsaved text when changing restart behavior.
- [LeanLspIntegrationProvider](backend/src/main/kotlin/plugin/lean/lsp/LeanLspIntegrationProvider.kt) integrates with the native JetBrains LSP client. `ObservedLspProcess` observes the existing stream so [LeanServerHub](backend/src/main/kotlin/plugin/lean/lsp/LeanServerHub.kt) can retain Lean-specific fields, track document synchronization, and route requests. Keep transport callbacks nonblocking and treat a server ID as one process lifetime.
- The InfoView path runs from [infoview/src](infoview/src) through [LeanInfoviewPanel](frontend/src/main/kotlin/plugin/lean/infoview/LeanInfoviewPanel.kt) and `LeanInfoviewApi` to [LeanInfoviewService](backend/src/main/kotlin/plugin/lean/infoview/LeanInfoviewService.kt). Update both ends when the browser message format changes. Preserve page-scoped requests, per-view Lean RPC sessions, and cleanup on reload or disposal.
- Follow the surrounding IntelliJ threading and lifecycle patterns. Use the owning project or client coroutine scope, keep blocking process work off the UI thread, and use read actions and undoable write commands where required. Check document versions or modification stamps before applying asynchronous results to the editor.
- Keep toolchain-dependent features tolerant of older servers. [LeanEnhancedHighlighting](backend/src/main/kotlin/plugin/lean/highlighting/LeanEnhancedHighlighting.kt) falls back to standard highlighting when augmentation fails to build, load, or run. Keep the startup and runtime recovery paths working.

## Lake dependency sources and native LSP

[LeanProjectRoots](backend/src/main/kotlin/plugin/lean/project/LeanProjectRoots.kt) excludes the Lake workspace's `.lake/` cache from project content and registers discovered dependency source roots as synthetic libraries. [LeanProjectRootsTest](src/test/kotlin/plugin/lean/LeanProjectRootsTest.kt) verifies that a registered source under `.lake/packages/` has `isInLibrarySource == true`, `isInContent == false`, and `isExcluded == false`. Build artifacts stay excluded.

In IDEA 2026.3.2, `ProjectFileIndex.isInContent()` honors exclusions and accepts three `WorkspaceFileKind` values, `CONTENT`, `TEST_CONTENT`, and `CONTENT_NON_INDEXABLE`. The other kinds (`EXTERNAL`, `EXTERNAL_SOURCE`, `EXTERNAL_NON_INDEXABLE`, and `CUSTOM`) do not qualify on their own. Regular library sources also use `EXTERNAL_SOURCE`. `CONTENT_NON_INDEXABLE` still changes content membership even though it skips indexing.

### Which LSP paths require project content?

The IDEA rows reflect the checked builds’ `lib/intellij.platform.lsp.impl.jar` and `lib/intellij.platform.projectModel.impl.jar` bytecode. The plugin uses the same workspace selection for descriptor startup, document readiness, and restarts. Only a local `.lean` file in project content or a source root reported by Lean qualifies. A path inside `.lake/packages/` can prompt source discovery. The file becomes eligible only after Lean reports its source root.

| Owner | Behavior | IDEA 2026.1.4 (261.26222.65) | IDEA 2026.2.4 (262.11879.100) | IDEA 2026.3.2 (263.9005.84) |
| --- | --- | --- | --- | --- |
| IDEA | `LspClientImpl.isSupportedFile` | Requires content before descriptor | Requires content before descriptor | Delegates to descriptor |
| IDEA | `LspOpenedFilesService` | Requires content before provider | Requires content before provider | Checks project and file trust |
| IDEA | `LspClientManagerImpl.startIfNeeded` scan | Requires content | Requires content | Requires content |
| IDEA | `CONTENT_NON_INDEXABLE` | Experimental file index API | Experimental file index API | Experimental file index API |
| Lean plugin | `LeanLspProjectService.workspaceFor` for a dependency | Workspace reporting the root | Workspace reporting the root | Workspace reporting the root |
| Lean plugin | `LeanServerHub.awaitDocument` | Open file owned by descriptor | Open file owned by descriptor | Open file owned by descriptor |
| Lean plugin | Startup after discovery or restart | Per-session `ensureClientStarted` | Per-session `ensureClientStarted` | Per-session `ensureClientStarted` |
| Lean plugin | Project document sync and colors | Native LSP | Native LSP | Native LSP |
| Lean plugin | Library document sync and colors | `LegacyLibraryDocuments` | `LegacyLibraryDocuments` | Native LSP |
| Lean plugin | Automatic library `didOpen` | Requests `dependencyBuildMode=never` | Requests `dependencyBuildMode=never` | Native Lean defaults |
| Lean plugin | File opened while discovery is pending | Reconcile after discovery | Reconcile after discovery | Recreate Lean clients to clear rejection |
| Editor fixture | Local package, both opening orders and delayed discovery | Lean 4.35 and 4.37 passed | Lean 4.37 passed | Lean 4.35 and 4.37 passed |
| Editor fixture | Mathlib 4.37, both opening orders | Passed | Passed | Passed |

Keep source roots as synthetic libraries. `CONTENT_NON_INDEXABLE` changes project membership and would require registration through the experimental workspace file index. IDEA still scans synthetic libraries for indexing. Highlighting adds no content roots or source-tree traversal.

[LegacyLibraryDocuments](backend/src/main/kotlin/plugin/lean/lsp/LegacyLibraryDocuments.kt) runs only on builds below 263. It shares the native client's process and dispatcher, listens for semantic token refreshes, and uses [LeanSemanticTokensSupport](backend/src/main/kotlin/plugin/lean/lsp/LeanSemanticTokensSupport.kt) to map the server's legend. Never enable both synchronization paths for the same file. On 263, the native client caches rejections by path. The public stop API operates on the provider, so recovering a late discovery can restart all Lean clients in that project.

[LeanLibraryHighlightingTest](src/test/kotlin/plugin/lean/LeanLibraryHighlightingTest.kt) records real LSP traffic and checks editor highlighters on a local package. See [README.md](README.md#building-the-plugin) for the opt-in command. The version checks ran classes compiled against 261 in each IDE's test runtime. A separate temporary fixture used Mathlib 4.37 and its pinned dependencies as local Lake packages. It checked the `path` variable and, after an edit and a restart with enhanced highlighting, the `findImports` function in `Mathlib/Tactic/Linter/DirectoryDependency.lean`. These checks inspect editor markup in headless IDEs.

### TODO

- [ ] In a live split IDE, open a Mathlib file before any project source and then with an existing server. Check that the remote editor paints the same semantic colors in both cases.
- [ ] With two remote views of the same dependency, close one view and verify that highlights persist until the final view closes.

## Build and verify

Use JDK 21 and the checked-in Gradle wrapper (`gradlew.bat` on Windows). [gradle.properties](gradle.properties) selects the IntelliJ SDK, and [build.gradle.kts](build.gradle.kts) defines the supported build range and verifier targets. Gradle provisions the SDK and the Node.js used for InfoView. The plugin build and JVM tests can run without Lean or elan installed.

```sh
./gradlew test
./gradlew :backend:test --tests 'plugin.lean.lsp.LeanImportOptimizerTest'
./gradlew :frontend:buildInfoview
./gradlew --no-daemon test buildPlugin verifyPluginStructure
```

- The last command matches [CI](.github/workflows/build.yml). The installable ZIP is under `build/distributions/`. Run `./gradlew verifyPlugin` for the separate binary compatibility check that downloads target IDEs. Use `-PverificationIdes=IU-2026.1.4` to select a single target.
- Root Kotlin tests exercise the assembled plugin with IntelliJ fixtures. Kotlin module tests are under each module’s `src/test/kotlin` and use JUnit 4 or IntelliJ test fixtures. The tooling tests use JUnit Jupiter under `tooling/src/test/java`. Reuse the fake elan fixture in [TestElan.kt](src/test/kotlin/plugin/lean/TestElan.kt) for assembled-plugin tests that need toolchain state.
- Use the checked-in [.run](.run) configurations for the IDE sandbox. `./gradlew runIdeSplitMode` launches the split-mode setup. Use a Lean project and an installed toolchain on the backend host to exercise live language features.
- The opt-in browser check uses a real Lean server and Chromium. Build InfoView assets first, set `LEAN_TEST_EXECUTABLE` to a Lean executable, and run `npm run check:local` from `infoview/` with Playwright Chromium installed or `PLAYWRIGHT_CHROMIUM_EXECUTABLE` set. See [the harness](infoview/manual-tests/infoview.spec.ts).
- Edit InfoView source and keep license notices alongside vendored code. The frontend build packages generated `infoview/dist/` assets as `lean/infoview` resources. Gradle regenerates those assets and the backend’s `lean/semantic-highlighting.zip`.
