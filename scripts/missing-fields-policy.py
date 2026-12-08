"""Shared missing-only rules. A verified source publication day already
satisfies a usable date; a month/range does not. Never replace it with upload."""
def known_date(row,obs):
    if obs.get("date",0)>0 and obs.get("dateKind")=="drive-created":return True
    return row.get("date",0)>0 and row.get("dateKind") in ("publication","drive-created") and (not row.get("dateEnd") or row["dateEnd"]==row["date"])
def missing(row,obs):
    return {field for field,known in (("size",obs.get("size") or row.get("size")),
        ("durationMs",obs.get("durationMs") or row.get("durationMs")),("date",known_date(row,obs))) if not known}
