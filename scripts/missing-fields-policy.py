"""Shared missing-only rules. A verified source publication day already
satisfies a usable date; a month/range does not. Never replace it with upload."""
def known_date(row,obs):
    if obs.get("date",0)>0 and obs.get("dateKind")=="drive-created":return True
    # The upload date is retained even when an unassigned Bot song still
    # has no confirmed publication day. It never needs scanning twice.
    if row.get("driveUploadDate",0)>0:return True
    return row.get("date",0)>0 and row.get("dateKind") in ("publication","drive-created","source-upload") and (not row.get("dateEnd") or row["dateEnd"]==row["date"])
def missing(row,obs):
    return {field for field,known in (("size",obs.get("size") or row.get("size")),
        ("durationMs",obs.get("durationMs") or row.get("durationMs")),("date",known_date(row,obs))) if not known}

def assigned_bot(row):
    return row.get("source")=="bot" and bool(row.get("archiveMonthId") or row.get("archiveMonthLabel") or row.get("dateKind")=="archive-month")
def priority(row,obs):
    fields=missing(row,obs)
    return (row.get("source")=="bot",0 if fields&{"size","durationMs"} else 1,
            0 if assigned_bot(row) else 1)
