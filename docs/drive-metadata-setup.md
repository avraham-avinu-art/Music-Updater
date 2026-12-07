# Drive metadata collection (read only)

The scan is currently blocked until a supported credential is supplied. A green audit
workflow does **not** indicate that metadata was retrieved.

1. Enable Google Drive API in an authorized Google Cloud project.
2. For public link-shared files, configure a restricted Drive API key in the repository's
   Actions secret `DRIVE_METADATA_API_KEY`, if the key can access those files.
3. For files that require an authorized account, configure `DRIVE_METADATA_OAUTH_JSON`
   with an authorized-user or service-account credential that has permission to read
   those specific files. Request only `https://www.googleapis.com/auth/drive.metadata.readonly`.
   Do not send credentials in chat, commit them, include them in an APK, or print them in logs.
4. Run the `Rescan Drive catalog metadata` workflow on
   `scan/fresh-missing-20261206`. It retains only file identity and allowed metadata.
   Provider limits and the previously requested source priority are respected.

The documented Drive v3 Files resource provides size (bytes), createdTime and md5Checksum.
It documents videoMediaMetadata.durationMillis for video, not a guaranteed audio duration.
The scanner keeps any returned duration as a candidate rather than claiming it is verified.
A UI details-pane observation needs independent validation and permitted access.
No Drive audio requests are made by the rescan or the missing-field scanner.

References:
- https://developers.google.com/workspace/drive/api/reference/rest/v3/files
- https://developers.google.com/workspace/drive/api/reference/rest/v3/files/get
- https://developers.google.com/workspace/drive/api/guides/api-specific-auth
