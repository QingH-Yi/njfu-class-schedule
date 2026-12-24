"""Shared, process-local pacing for read-only academic traffic. No account data is stored."""
from collections import deque
from contextlib import contextmanager
from contextvars import ContextVar
from datetime import timezone
from email.utils import parsedate_to_datetime
import math
import os
import re
from threading import Condition
import time

from .errors import MaintenanceError, NjfuError, RateLimitedError


DEFAULT_INTERVAL = 10.0
QUERY_BUDGET = 900.0
QUEUE_BUDGET = 90.0


def configured_interval():
    # Operator setting in seconds. An accidental zero/NaN must not disable pacing.
    try:
        n = float(os.environ.get("NJFU_JWXT_READ_INTERVAL_SECONDS", str(DEFAULT_INTERVAL)))
    except ValueError:
        n = DEFAULT_INTERVAL
    return min(30.0, max(DEFAULT_INTERVAL, n)) if math.isfinite(n) else DEFAULT_INTERVAL


def retry_seconds(value, wall):
    text = (value or "").strip()
    if re.fullmatch(r"[0-9]+", text):
        n = text.lstrip("0") or "0"
        # Do not convert arbitrary-length digits. Such instructions outlast this process.
        return max(1, int(n)) if len(n) <= 12 else 10**12
    try:
        date = parsedate_to_datetime(text)
        if date.tzinfo is None:
            date = date.replace(tzinfo=timezone.utc)
        return max(1, math.ceil(date.timestamp() - wall()))
    except (ValueError, TypeError, OverflowError, OSError):
        return 30


class _HasDelay:
    def to_dict(self, tool=None):
        result = super().to_dict(tool)
        result["error"]["retryAfterSeconds"] = self.seconds
        return result


class AcademicCooldown(_HasDelay, RateLimitedError):
    def __init__(self, seconds):
        super().__init__("教务请求过于频繁，请稍后重试", system="jwxt", http_status=429)
        self.seconds = max(1, math.ceil(seconds))

class AcademicUnavailable(_HasDelay, MaintenanceError):
    def __init__(self, seconds):
        super().__init__("教务暂不可用，请按学校给出的时间重试", system="jwxt", http_status=503)
        self.seconds = max(1, math.ceil(seconds))


class AcademicCancelled(NjfuError):
    def __init__(self):
        super().__init__("校园账号正在处理认证，已停止此前教务查询",
                         kind="academic_cancelled",system="jwxt")


class AcademicPacer:
    def __init__(self, interval=DEFAULT_INTERVAL, *, clock=time.monotonic, wall=time.time, wait=None):
        self.interval, self.clock, self.wall = interval, clock, wall
        self.wait = wait or (lambda cv, seconds: cv.wait(seconds))
        self.cv, self.queue = Condition(), deque()
        self.active, self.next_start, self.blocked_until = False, 0.0, 0.0
        self.block_error = AcademicCooldown
        self.generation, self.pauses = 0, 0

    def pause_for_auth(self):
        with self.cv:
            self.pauses += 1
            self.generation += 1
            self.cv.notify_all()

    def resume_after_auth(self):
        with self.cv:
            self.pauses = max(0,self.pauses-1)
            self.cv.notify_all()

    def _check(self, generation):
        if self.pauses or generation != self.generation:
            raise AcademicCancelled()

    def begin_read(self):
        with self.cv:
            self._check(self.generation)
            return self.generation

    def check_read(self, generation):
        with self.cv:
            self._check(generation)

    def cool(self, header=None, reason=AcademicCooldown):
        with self.cv:
            now = self.clock()
            until = now + retry_seconds(header, self.wall)
            if until >= self.blocked_until:
                self.blocked_until, self.block_error = until, reason
            self.cv.notify_all()
            return self.block_error(self.blocked_until - now)

    def send(self, deadline, work, *, generation=None):
        token = object()
        with self.cv:
            generation = self.generation if generation is None else generation
            self._check(generation)
            start = self.clock()
            if start < self.blocked_until:
                raise self.block_error(self.blocked_until-start)
            if len(self.queue) >= 6:
                raise NjfuError("教务查询正在排队", kind="academic_busy", system="jwxt")
            self.queue.append(token)
            try:
                while True:
                    self._check(generation)
                    now = self.clock()
                    if now < self.blocked_until:
                        raise self.block_error(self.blocked_until-now)
                    left = min(deadline, start+QUEUE_BUDGET) - now
                    if left <= 0:
                        raise NjfuError("等待教务查询超时", kind="academic_busy", system="jwxt")
                    turn = not self.active and self.queue[0] is token
                    gap = self.next_start - now
                    if turn and gap <= 0:
                        self.active = True
                        self.next_start = now + self.interval
                        break
                    if turn and gap >= left:
                        raise NjfuError("等待教务查询超时", kind="academic_busy", system="jwxt")
                    self.wait(self.cv, min(left, gap) if turn else left)
            finally:
                self.queue.remove(token)
                self.cv.notify_all()
        try:
            return work()
        finally:
            with self.cv:
                self.active = False
                self.cv.notify_all()
                # Preserve network pacing/cooldown from an in-flight attempt but
                # never return its data or stale auth error after an account action.
                self._check(generation)


PACER = AcademicPacer(configured_interval())
READ_DEADLINE = ContextVar("jwxt_read_deadline", default=None)
READ_GENERATION = ContextVar("jwxt_read_generation", default=None)


def pause_for_auth():
    PACER.pause_for_auth()


def resume_after_auth():
    PACER.resume_after_auth()


@contextmanager
def query_scope(generation):
    """Guard read-triggered SSO exchanges without slowing explicit account actions."""
    pacer = PACER
    pacer.check_read(generation)
    token = READ_GENERATION.set(generation)
    try:
        yield
    finally:
        READ_GENERATION.reset(token)
        pacer.check_read(generation)


@contextmanager
def read_scope(deadline, generation=None):
    pacer = PACER
    generation = pacer.begin_read() if generation is None else generation
    pacer.check_read(generation)
    token = READ_DEADLINE.set(deadline)
    epoch_token = READ_GENERATION.set(generation)
    try:
        yield
    finally:
        READ_DEADLINE.reset(token)
        READ_GENERATION.reset(epoch_token)
        pacer.check_read(generation)
