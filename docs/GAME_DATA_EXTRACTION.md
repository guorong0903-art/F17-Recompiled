# FIFA 17 game-data extraction

The Android launcher can scan an Xbox 360 disc image with the bounded, read-only
`XdvdfsReader` and copy regular-file extents to a user-selected Storage Access
Framework (SAF) folder through `XdvdfsExtractor`.

## User flow

1. Import a legally obtained FIFA 17 Xbox 360 ISO/XISO in the launcher.
2. Wait for the existing FIFA 17 XEX/title-ID verification to complete.
3. Open **Game Library → Extraction Destination** and select a writable folder.
4. Choose **Scan / Extract Game Files**. The app scans the XDVDFS directory tree,
   then streams each file into the selected folder.
5. Existing destination files are not overwritten. A numbered name is chosen
   when a file already exists.

The original disc image is read-only. The extractor does not patch or alter it.
It uses a bounded directory parser and positional reads; it does not load the
whole image or whole file payloads into memory. SAF providers without document
rename support use a second streamed copy to finalize a temporary file.

After each source file is streamed, the extractor records its SHA-256 digest in
`FIFA17_XDVDFS_MANIFEST.txt`, alongside the path, byte length, and source image
offset. It then reopens the finalized destination document and checks both its
byte length and SHA-256 against the source digest. A file that fails read-back
verification is rejected and its incomplete destination document is removed.
The manifest begins with an INCOMPLETE status and receives its final
COMPLETE marker only after all entries are written, all enumerated regular files
pass destination read-back verification, and aggregate file/byte totals match
the scan.

## What extraction does and does not mean

This stage copies the files exposed by the XDVDFS filesystem. It does not yet
decode proprietary FIFA 17 asset containers or prove that every model, player,
animation, audio bank, database, or stadium asset has been semantically
identified. Those formats require separate format research and parsers.

A successful directory scan or synthetic unit test is not proof that a
particular retail image is complete, nor proof that the Xenia/Xeo runtime can
boot it. Real-image validation and Android-device gameplay tests remain
separate acceptance steps.

## Safety and limitations

- Use only a game image you are legally entitled to use.
- No commercial game image is stored in this repository or in CI artifacts.
- Destination storage must have enough free space; the SAF provider may not
  expose a reliable free-space estimate.
- Extraction can be stopped by Android, storage-provider errors, or insufficient
  space. The current UI reports failures; it does not claim rollback of files
  already completed.
