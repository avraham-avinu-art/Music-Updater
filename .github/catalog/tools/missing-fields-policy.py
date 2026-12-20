"""Shared missing-only rules. A verified source publication day already
satisfies a usable date; a month/range does not. Never replace it with upload."""
# SOURCE_SIZE_POLICY_V2: a published catalog size is complete.
import urllib.parse
ARCHIVES=(".zip",".rar",".7z",".tar",".gz",".tgz",".bz2",".tbz",".tbz2",".xz",".txz",".zst",".tzst",".cab",".arj",".lzma",".lz4",".z")
ARCHIVE_MIMES={"application/zip","application/x-zip-compressed","application/vnd.rar","application/x-rar-compressed","application/x-7z-compressed","application/gzip","application/x-gzip","application/x-bzip2","application/x-xz","application/zstd","application/x-tar","application/vnd.ms-cab-compressed","application/x-arj","application/x-lzma","application/x-lz4","application/x-compress"}
def archive(row):
    return row.get("mime","").split(";")[0].lower() in ARCHIVE_MIMES or any(str(v).lower().endswith(ARCHIVES) for v in (row.get("fileName",""),urllib.parse.unquote(urllib.parse.urlsplit(row.get("url","")).path)))
def known_size(row,obs):
    return bool(obs.get("size") or row.get("size") or (row.get("sizeEstimate") and not row.get("calculatedSize")))
def actual_duration(row,obs):
    return bool(obs.get("durationMs") or row.get("durationMs"))
def known_duration(row,obs):
    return archive(row) or actual_duration(row,obs)
def needs_media_fields(row,obs):
    return not (known_size(row,obs) and known_duration(row,obs))
def known_drive_upload(row,obs):
    return bool((obs.get("date",0)>0 and obs.get("dateKind")=="drive-created")
                or row.get("driveUploadDate",0)>0
                or (row.get("date",0)>0 and row.get("dateKind")=="drive-created"))
def known_usable_date(row,obs):
    # Publication precision and verified file-upload evidence are not the same.
    # A Bot day becomes the canonical publication/search day only under the
    # two-group policy in the indexed catalog, not just because it was observed.
    exact=row.get("date",0)>0 and row.get("dateKind") in ("publication","drive-created","source-upload") and (not row.get("dateEnd") or row["dateEnd"]==row["date"])
    return bool(exact or (row.get("source")!="bot" and known_drive_upload(row,obs)))
def known_date(row,obs):
    # All Bot records require their own verified Drive upload evidence, even
    # when an independently published day is already known.
    if row.get("source")=="bot":
        return bool(known_drive_upload(row,obs) or obs.get("verifiedDriveModified")
                    or (row.get("date") and row.get("dateKind") in ("drive-modified","archive-arrival","user-approved")))
    return known_usable_date(row,obs)
def missing(row,obs):
    return {field for field,known in (("size",known_size(row,obs)),
        ("durationMs",known_duration(row,obs)),("date",known_date(row,obs))) if not known}

def assigned_bot(row):
    return row.get("source")=="bot" and bool(row.get("archiveMonthId") or row.get("archiveMonthLabel") or row.get("dateKind")=="archive-month")
def priority(row,obs):
    fields=missing(row,obs)
    return (row.get("source")=="bot",0 if fields&{"size","durationMs"} else 1,
            0 if assigned_bot(row) else 1)
