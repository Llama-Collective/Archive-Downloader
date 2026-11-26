## 1.0.25
- Fixed the world archive size-limit bypass: the 1 GB extraction budget now includes temporary and nested ZIP writes, with limits checked before writing each chunk.
- Capped attachment downloads at 512 MiB, bounded archive entries and directories, rejected unsafe paths and inconsistent ZIP metadata, and cleaned up failed extractions before caching archives.
- Fixed input overriding Minecraft