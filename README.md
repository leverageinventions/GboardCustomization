# Gboard Snippets Panel Theme (Morphe Add-on Patch)

Minimal standalone Morphe patch that overrides the hardcoded ARGB colors inside GboardWu's **Snippets & Scripts** floating panel (`GboardTopRowFloatingPanelRuntime$Palette`).

## Usage

1. Edit the hex color constants in `patches/src/main/kotlin/com/custom/gboard/SnippetsPanelThemePatch.kt`.
2. Bump `version=` in `gradle.properties` whenever you want Morphe Manager to detect a new update.
3. Push to `main` (or trigger **Build and Release Morphe Patch** under the **Actions** tab).
4. Add this repository's raw `patches-bundle.json` URL as an additional source in Morphe Manager alongside `jasonwu1994/Gboard-patches`.
5. Keep all of Jason's patches enabled (including **Snippets & Scripts**) and enable **Snippets & Scripts Panel Custom Colors**.
