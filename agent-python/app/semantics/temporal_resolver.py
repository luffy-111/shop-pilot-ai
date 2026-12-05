"""将类型化时间表达计算为 P02 使用的 UTC 毫秒半开区间。"""

from datetime import UTC, date, datetime, time, timedelta, timezone
from typing import Literal, Self, assert_never

from pydantic import TypeAdapter, model_validator

from app.schemas import StrictModel, UtcTime, valid_p02_interval
from app.semantics.intent import RecentFullDays, RelativeTime, ShanghaiDateRange, TimeExpression, UnresolvedTime

# 沿用 Part 4 的现代上海自然日边界，1992 年起为 UTC+08:00。
_SHANGHAI = timezone(timedelta(hours=8))
_UTC_TIME: TypeAdapter[str] = TypeAdapter(UtcTime)


class SalesInterval(StrictModel):
    start_time: UtcTime
    end_time: UtcTime
    time_zone: Literal["Asia/Shanghai"] = "Asia/Shanghai"

    @model_validator(mode="after")
    def validate_interval(self) -> Self:
        if not valid_p02_interval(self.start_time, self.end_time):
            raise ValueError("Interval exceeds P02 bounds")
        return self


class TemporalResolutionError(ValueError):
    """时间候选无法形成受支持的连续区间。"""


def valid_turn_anchor(anchor: str) -> bool:
    """冻结的上海营业日期范围与 Java 普通轮次一致。"""
    try:
        return datetime.fromisoformat(_UTC_TIME.validate_python(anchor, strict=True)).astimezone(_SHANGHAI).year >= 1992
    except (ValueError, OverflowError):
        return False


def _relative_bounds(
    expression: RelativeTime | RecentFullDays, anchor: datetime,
) -> tuple[datetime, datetime]:
    today = datetime.combine(anchor.date(), time.min, _SHANGHAI)
    if isinstance(expression, RecentFullDays):
        return today - timedelta(days=expression.days), today
    kind = expression.kind
    week = today - timedelta(days=today.weekday())
    month = today.replace(day=1)
    match kind:
        case "TODAY_TO_ANCHOR":
            return today, anchor
        case "YESTERDAY":
            return today - timedelta(days=1), today
        case "DAY_BEFORE_YESTERDAY":
            return today - timedelta(days=2), today - timedelta(days=1)
        case "THIS_WEEK_TO_ANCHOR":
            return week, anchor
        case "LAST_WEEK":
            return week - timedelta(days=7), week
        case "THIS_MONTH_TO_ANCHOR":
            return month, anchor
        case "LAST_MONTH":
            return (month - timedelta(days=1)).replace(day=1), month
    assert_never(kind)


def _utc_millis(value: datetime) -> str:
    return value.astimezone(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def resolve(expression: TimeExpression, *, server_time: str) -> SalesInterval:
    """使用调用方已核验的 P01 时间。区间计算本身不授予执行权限。"""
    if isinstance(expression, UnresolvedTime):
        raise TemporalResolutionError("Unresolved time expression")
    try:
        anchor = datetime.fromisoformat(_UTC_TIME.validate_python(server_time, strict=True))
        if isinstance(expression, (RelativeTime, RecentFullDays)):
            first, limit = _relative_bounds(expression, anchor.astimezone(_SHANGHAI))
        elif isinstance(expression, ShanghaiDateRange):
            first = datetime.combine(date.fromisoformat(expression.start_date), time.min, _SHANGHAI)
            last = date.fromisoformat(expression.end_date)
            limit = datetime.combine(last + timedelta(days=1), time.min, _SHANGHAI)
        else:
            return SalesInterval(start_time=expression.start_time, end_time=expression.end_time)
        if first.year < 1992:
            raise ValueError("Shanghai civil dates before 1992 are unsupported")
        return SalesInterval(start_time=_utc_millis(first), end_time=_utc_millis(limit))
    except (ValueError, OverflowError):
        raise TemporalResolutionError("Time expression does not produce a valid P02 interval") from None
