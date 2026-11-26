## Unreleased
- Fixed the world archive size-limit bypass: the 1 GB extraction budget now includes temporary and nested ZIP writes, with limits checked before writing each chunk.
- Capped attachment downloads at 512 MiB, bounded archive entries and directories, rejected unsafe paths and inconsistent ZIP metadata, and cleaned up failed extractions before caching archives.

## 1.0.23
- Hardened security for the mod, it no longer allows downloads with mismatched hashes and filenames are normalized in the client. These changes are a precaution in case an archive gets compromised.
