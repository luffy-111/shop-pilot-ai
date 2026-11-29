from datetime import datetime, timedelta

import pytest
from pydantic import TypeAdapter, ValidationError

from app.clients.p02_client import P02Request
from app.semantics.evidence import Evidence
from app.semantics.intent import RecentFullDays, RelativeTime, ShanghaiDateRange, TimeExpression, UtcInterval
from app.semantics.temporal_resolver import SalesInterval, TemporalResolutionError, resolve


ANCHOR = "2026-11-04T08:15:20.123Z"
EVIDENCE = Evidence(quote="原文日期", occurrence=None)
EXPRESSION = TypeAdapter(TimeExpression)
MINIMUM = "1970-01-01T00:00:01.000Z"
MAXIMUM = "3001-01-19T00:00:00.000Z"


@pytest.mark.parametrize(("kind", "anchor", "start", "end"), [
    ("TODAY_TO_ANCHOR", ANCHOR, "2026-11-03T16:00:00.000Z", ANCHOR),
    ("YESTERDAY", ANCHOR, "2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z"),
    ("DAY_BEFORE_YESTERDAY", ANCHOR, "2026-11-01T16:00:00.000Z", "2026-11-02T16:00:00.000Z"),
    ("THIS_WEEK_TO_ANCHOR", ANCHOR, "2026-11-01T16:00:00.000Z", ANCHOR),
    ("LAST_WEEK", ANCHOR, "2026-10-25T16:00:00.000Z", "2026-11-01T16:00:00.000Z"),
    ("THIS_MONTH_TO_ANCHOR", ANCHOR, "2026-10-31T16:00:00.000Z", ANCHOR),
    ("LAST_MONTH", ANCHOR, "2026-09-30T16:00:00.000Z", "2026-10-31T16:00:00.000Z"),
    ("YESTERDAY", "2026-11-03T15:59:59.999Z", "2026-11-01T16:00:00.000Z", "2026-11-02T16:00:00.000Z"),
    ("YESTERDAY", "2026-11-03T16:00:00.000Z", "2026-11-02T16:00:00.000Z", "2026-11-03T16:00:00.000Z"),
    ("TODAY_TO_ANCHOR", "2026-11-03T16:00:00.001Z", "2026-11-03T16:00:00.000Z", "2026-11-03T16:00:00.001Z"),
    ("LAST_WEEK", "2026-11-01T16:00:00.000Z", "2026-10-25T16:00:00.000Z", "2026-11-01T16:00:00.000Z"),
    ("THIS_WEEK_TO_ANCHOR", "2026-11-01T16:00:00.001Z", "2026-11-01T16:00:00.000Z", "2026-11-01T16:00:00.001Z"),
    ("LAST_MONTH", "2027-01-01T01:00:00.000Z", "2026-11-30T16:00:00.000Z", "2026-12-31T16:00:00.000Z"),
    ("LAST_MONTH", "2024-02-29T16:00:00.000Z", "2024-01-31T16:00:00.000Z", "2024-02-29T16:00:00.000Z"),
    ("YESTERDAY", "2024-02-29T16:00:00.000Z", "2024-02-28T16:00:00.000Z", "2024-02-29T16:00:00.000Z"),
    ("THIS_MONTH_TO_ANCHOR", "2026-12-31T16:00:00.001Z", "2026-12-31T16:00:00.000Z", "2026-12-31T16:00:00.001Z"),
])
def test_relative_calendar_boundaries(kind, anchor, start, end):
    expression = RelativeTime(kind=kind, evidence=EVIDENCE)
    interval = resolve(expression, server_time=anchor)
    assert (interval.start_time, interval.end_time, interval.time_zone) == (start, end, "Asia/Shanghai")


@pytest.mark.parametrize(("days", "start"), [
    (1, "2026-11-02"), (3, "2026-10-31"), (7, "2026-10-27"), (10, "2026-10-24"), (15, "2026-10-19"),
    (30, "2026-10-04"), (90, "2026-08-05"), (365, "2025-11-03"), (366, "2025-11-02"),
])
def test_recent_full_day_lengths_remain_valid_p02_requests(days, start):
    expression = RecentFullDays(kind="RECENT_FULL_DAYS", days=days, evidence=EVIDENCE)
    interval = resolve(expression, server_time=ANCHOR)
    assert interval.start_time == f"{start}T16:00:00.000Z"
    assert interval.end_time == "2026-11-03T16:00:00.000Z"
    assert datetime.fromisoformat(interval.end_time) - datetime.fromisoformat(interval.start_time) == timedelta(days=days)
    request = P02Request(tool_call_id="offline-check", **interval.model_dump())
    assert (request.start_time, request.end_time) == (interval.start_time, interval.end_time)


def test_half_month_uses_fifteen_days_excluding_today():
    expression = RecentFullDays(kind="RECENT_FULL_DAYS", days=15, evidence=Evidence(quote="最近半个月", occurrence=None))
    interval = resolve(expression, server_time=ANCHOR)
    assert (interval.start_time, interval.end_time) == ("2026-10-19T16:00:00.000Z", "2026-11-03T16:00:00.000Z")


def test_recent_366_days_with_the_first_supported_shanghai_midnight():
    expression = RecentFullDays(kind="RECENT_FULL_DAYS", days=366, evidence=EVIDENCE)
    interval = resolve(expression, server_time="1992-12-31T16:00:00.000Z")
    assert (interval.start_time, interval.end_time) == ("1991-12-31T16:00:00.000Z", "1992-12-31T16:00:00.000Z")
    with pytest.raises(TemporalResolutionError):
        resolve(expression, server_time="1992-12-31T15:59:59.999Z")


@pytest.mark.parametrize("days", [0, -1, 367, 10.0, 1.5, True, "7"])
def test_recent_days_must_be_a_strict_integer_in_range(days):
    with pytest.raises(ValidationError):
        RecentFullDays(kind="RECENT_FULL_DAYS", days=days, evidence=EVIDENCE)


@pytest.mark.parametrize(("start_date", "end_date", "start", "end"), [
    ("2026-11-08", "2026-11-09", "2026-11-07T16:00:00.000Z", "2026-11-09T16:00:00.000Z"),
    ("2024-02-29", "2024-02-29", "2024-02-28T16:00:00.000Z", "2024-02-29T16:00:00.000Z"),
    ("2024-02-29", "2024-03-01", "2024-02-28T16:00:00.000Z", "2024-03-01T16:00:00.000Z"),
    ("2026-12-31", "2027-01-02", "2026-12-30T16:00:00.000Z", "2027-01-02T16:00:00.000Z"),
    ("1992-01-01", "1992-01-01", "1991-12-31T16:00:00.000Z", "1992-01-01T16:00:00.000Z"),
    ("2024-01-01", "2024-12-31", "2023-12-31T16:00:00.000Z", "2024-12-31T16:00:00.000Z"),
])
def test_shanghai_date_range_includes_both_natural_days(start_date, end_date, start, end):
    expression = ShanghaiDateRange(
        kind="SHANGHAI_DATE_RANGE", start_date=start_date, end_date=end_date, evidence=EVIDENCE,
    )
    interval = resolve(expression, server_time=ANCHOR)
    assert (interval.start_time, interval.end_time) == (start, end)


@pytest.mark.parametrize(("start_date", "end_date"), [
    ("2026-11-09", "2026-11-08"), ("2026-11-10", "2026-11-08"),
    ("2024-01-01", "2025-01-01"), ("1991-12-31", "1992-01-01"),
    ("9999-12-31", "9999-12-31"), ("3001-01-18", "3001-01-19"),
])
def test_shanghai_date_ranges_that_cannot_form_a_valid_p02_interval(start_date, end_date):
    expression = ShanghaiDateRange(
        kind="SHANGHAI_DATE_RANGE", start_date=start_date, end_date=end_date, evidence=EVIDENCE,
    )
    with pytest.raises(TemporalResolutionError):
        resolve(expression, server_time=ANCHOR)


@pytest.mark.parametrize(("start", "end"), [
    (MINIMUM, "1970-01-01T00:00:01.001Z"),
    ("2024-01-01T00:00:00.123Z", "2025-01-01T00:00:00.123Z"),
    ("3001-01-18T23:59:59.999Z", MAXIMUM),
])
def test_explicit_utc_preserves_canonical_endpoints(start, end):
    expression = UtcInterval(kind="UTC_INTERVAL", start_time=start, end_time=end, evidence=EVIDENCE)
    interval = resolve(expression, server_time=ANCHOR)
    assert (interval.start_time, interval.end_time) == (start, end)
    with pytest.raises(ValidationError, match="frozen"):
        setattr(interval, "end_time", start)


@pytest.mark.parametrize(("start", "end"), [
    ("1970-01-01T00:00:00.999Z", MINIMUM), (MINIMUM, MINIMUM),
    ("1970-01-01T00:00:01.001Z", MINIMUM),
    ("2024-01-01T00:00:00.123Z", "2025-01-01T00:00:00.124Z"),
    (MAXIMUM, "3001-01-19T00:00:00.001Z"),
])
def test_explicit_utc_rejects_p02_bounds_violations(start, end):
    expression = UtcInterval(kind="UTC_INTERVAL", start_time=start, end_time=end, evidence=EVIDENCE)
    with pytest.raises(TemporalResolutionError):
        resolve(expression, server_time=ANCHOR)
    with pytest.raises(ValidationError):
        P02Request(tool_call_id="offline-check", start_time=start, end_time=end, time_zone="Asia/Shanghai")


@pytest.mark.parametrize(("kind", "anchor"), [
    ("TODAY_TO_ANCHOR", "2026-11-03T16:00:00.000Z"),
    ("THIS_WEEK_TO_ANCHOR", "2026-11-01T16:00:00.000Z"),
    ("THIS_MONTH_TO_ANCHOR", "2026-10-31T16:00:00.000Z"),
    ("YESTERDAY", "1991-12-31T16:00:00.000Z"),
    ("YESTERDAY", "9999-12-31T23:59:59.999Z"),
    ("YESTERDAY", "2026-11-04T16:00:00.000+08:00"),
    ("YESTERDAY", "2026-11-04T08:15:20Z"),
    ("YESTERDAY", "2026-11-04T08:15:20.1234Z"),
    ("YESTERDAY", "2026-02-30T08:15:20.123Z"),
])
def test_invalid_anchor_or_empty_relative_window(kind, anchor):
    with pytest.raises(TemporalResolutionError):
        resolve(RelativeTime(kind=kind, evidence=EVIDENCE), server_time=anchor)


@pytest.mark.parametrize("fields", [
    {"kind": "SHANGHAI_DATE_RANGE", "start_date": "2026-02-30", "end_date": "2026-03-02"},
    {"kind": "SHANGHAI_DATE_RANGE", "start_date": "2026-2-28", "end_date": "2026-03-02"},
    {"kind": "SHANGHAI_DATE_RANGE", "start_date": "2026-02-28", "end_date": "2026-03-02", "time_zone": "Europe/Paris"},
    {"kind": "NON_CONTIGUOUS", "ranges": ["工作日", "排除周末"]},
    {"kind": "YESTERDAY", "start_time": "2026-11-02T16:00:00.000Z"},
    {"kind": "UTC_INTERVAL", "start_time": "2026-11-03T00:00:00.000+08:00", "end_time": ANCHOR},
    {"kind": "UTC_INTERVAL", "start_time": "2026-11-03T16:00:00.0000Z", "end_time": ANCHOR},
])
def test_wrong_shapes_calendars_precision_and_time_zones_are_rejected(fields):
    with pytest.raises(ValidationError):
        EXPRESSION.validate_python({"evidence": EVIDENCE, **fields}, strict=True)


def test_unresolved_time_can_be_preserved_but_cannot_form_an_interval():
    expression = EXPRESSION.validate_python({"kind": "UNRESOLVED", "evidence": EVIDENCE}, strict=True)
    with pytest.raises(TemporalResolutionError, match="Unresolved"):
        resolve(expression, server_time=ANCHOR)
    with pytest.raises(ValidationError):
        SalesInterval(start_time=MINIMUM, end_time="1970-01-01T00:00:01.001Z", time_zone="UTC")
