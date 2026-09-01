# Changelog

All notable changes to FocusAide will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- Add the Dispersed Comments reading surface with density and stable distribution settings, dynamic editor-aware pagination, and read-only language-specific block inlays.
- Preserve safe EPUB images in reading order and expose transient zoomable image previews from Dispersed Comments.

### Fixed

- Restore JCEF class loading on IntelliJ IDEA 2026.2 by declaring its optional bundled plugin dependency and updating the build target to Java 25.

## [0.1.0] - 2026-07-14

### Added

- EPUB 2/3 and TXT managed-library import with duplicate detection and per-file reports.
- Tool Window, documentation popup, completion-style popup, comment inlay, and status-bar reading surfaces.
- Stable semantic progress, table-of-contents navigation, cross-window refresh, and restart-safe resume.
- SQLite persistence, safe data-directory migration, schema backups, and managed-file deletion.
- Offline EPUB sanitization, bounded local-image rendering, external-link confirmation, and archive safety limits.
- English and Simplified Chinese UI, configurable reading style, lifecycle hiding, packaging, and verifier configuration.
- IntelliJ IDEA 2026.1 (build 261) compatibility, validated against IU-261.26222.65.

[Unreleased]: https://github.com/Dlinw/FocusAide/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/Dlinw/FocusAide/releases/tag/v0.1.0
