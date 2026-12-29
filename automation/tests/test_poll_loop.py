import importlib.util
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import Mock, patch

MODULE_PATH = Path(__file__).parents[1] / "poll_loop.py"
SPEC = importlib.util.spec_from_file_location("poll_loop", MODULE_PATH)
poll_loop = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(poll_loop)

SYNC_PATH = Path(__file__).parents[1] / "scripts" / "market_pulse_sync.py"
SYNC_SPEC = importlib.util.spec_from_file_location("market_pulse_sync", SYNC_PATH)
market_pulse_sync = importlib.util.module_from_spec(SYNC_SPEC)
SYNC_SPEC.loader.exec_module(market_pulse_sync)

BEIJING = timezone(timedelta(hours=8))
# 2026-08-31 是周一，2026-08-29 是周六
MONDAY_AFTERNOON = datetime(2026, 8, 31, 16, 31, tzinfo=BEIJING)
MONDAY_MORNING = datetime(2026, 8, 31, 16, 29, tzinfo=BEIJING)
SATURDAY = datetime(2026, 8, 29, 16, 31, tzinfo=BEIJING)


def idle_pool_sync(latest_trade_date=None, sync_result=True):
    """一个不会碰网络的 index_pool_sync 替身。

    真模块 import 进来会去读 BACKEND_API_URL，测试里必须把它换掉，
    否则断言结果会随「跑测试的墙上时间」变化。
    """
    module = Mock()
    module.PROBE_INDEX_CODE = "SH000300"
    module.latest_valuation_trade_date.return_value = latest_trade_date
    module.prices_synced_today.return_value = True
    module.sync_index_pool.return_value = sync_result
    return module


class PollLoopTests(unittest.TestCase):
    def test_aligns_to_next_clock_minute(self):
        now = datetime(2026, 8, 29, 20, 20, 0, tzinfo=BEIJING)
        self.assertAlmostEqual(poll_loop.seconds_until_next_minute(now), 60.0)

        late = datetime(2026, 8, 29, 20, 20, 45, tzinfo=BEIJING)
        self.assertAlmostEqual(poll_loop.seconds_until_next_minute(late), 15.0)

    def test_off_grid_time_still_waits_for_next_minute(self):
        now = datetime(2026, 8, 29, 20, 17, 12, tzinfo=BEIJING)
        self.assertAlmostEqual(poll_loop.seconds_until_next_minute(now), 48.0)

    def test_run_once_forces_poll_mode(self):
        report = Mock()
        poll_loop.run_once(daily_report=report, index_pool_sync=idle_pool_sync())
        report.main.assert_called_once()
        self.assertEqual(poll_loop.os.environ.get("MODE"), "poll")

    def test_run_once_does_not_stop_loop_on_script_exit(self):
        report = Mock()
        report.main.side_effect = SystemExit(1)
        poll_loop.run_once(daily_report=report, index_pool_sync=idle_pool_sync())


class IndexPoolGateTests(unittest.TestCase):
    """指数池的日更门控：只按日期，与订阅无关。"""

    def test_syncs_after_half_past_four_when_todays_row_is_missing(self):
        self.assertTrue(poll_loop.should_sync_index_pool(MONDAY_AFTERNOON, "2026-08-28"))

    def test_does_not_sync_before_the_cutoff(self):
        self.assertFalse(poll_loop.should_sync_index_pool(MONDAY_MORNING, "2026-08-28"))

    def test_does_not_sync_twice_in_one_day(self):
        self.assertFalse(poll_loop.should_sync_index_pool(MONDAY_AFTERNOON, "2026-08-31"))

    def test_retries_today_when_the_price_segment_did_not_settle(self):
        """估值写成了、日线全失败：不能因为估值日期是今天就把门关到明天。"""
        self.assertTrue(poll_loop.should_sync_index_pool(
            MONDAY_AFTERNOON, "2026-08-31", prices_settled=False))

    def test_a_settled_price_segment_keeps_the_gate_closed_today(self):
        self.assertFalse(poll_loop.should_sync_index_pool(
            MONDAY_AFTERNOON, "2026-08-31", prices_settled=True))

    def test_does_not_sync_on_weekends(self):
        self.assertFalse(poll_loop.should_sync_index_pool(SATURDAY, "2026-08-28"))

    def test_a_missing_database_row_opens_the_gate(self):
        self.assertTrue(poll_loop.should_sync_index_pool(MONDAY_AFTERNOON, None))

    def test_the_gate_reads_the_pool_sync_own_probe_index(self):
        module = idle_pool_sync(latest_trade_date="2026-08-31")
        poll_loop.sync_index_pool_once(index_pool_sync=module, now=MONDAY_AFTERNOON)

        module.latest_valuation_trade_date.assert_called_once_with(module.PROBE_INDEX_CODE)
        module.sync_index_pool.assert_not_called()

    def test_a_due_sync_calls_the_real_thing_once(self):
        module = idle_pool_sync(latest_trade_date="2026-08-28")
        self.assertTrue(poll_loop.sync_index_pool_once(index_pool_sync=module, now=MONDAY_AFTERNOON))
        module.sync_index_pool.assert_called_once_with()

    def test_a_broken_sync_never_escapes_into_the_loop(self):
        # 它跟在订阅生成后面跑：漏做一次订阅和进程崩掉是两件事
        module = idle_pool_sync(latest_trade_date="2026-08-28")
        module.sync_index_pool.side_effect = RuntimeError("炸了")

        self.assertFalse(poll_loop.sync_index_pool_once(index_pool_sync=module, now=MONDAY_AFTERNOON))


class MarketPulseGateTests(unittest.TestCase):
    """大盘与 ETF 消息面日报 15:35 收盘后日更门控。"""

    def test_syncs_after_15_35_on_weekday_when_not_settled(self):
        due = datetime(2026, 8, 31, 15, 36, tzinfo=BEIJING)
        self.assertTrue(poll_loop.should_sync_market_pulse(due, None))
        self.assertTrue(poll_loop.should_sync_market_pulse(due, "2026-08-28"))

    def test_does_not_sync_before_15_35_or_twice_or_on_weekend(self):
        before = datetime(2026, 8, 31, 15, 34, tzinfo=BEIJING)
        due = datetime(2026, 8, 31, 15, 40, tzinfo=BEIJING)
        self.assertFalse(poll_loop.should_sync_market_pulse(before, None))
        self.assertFalse(poll_loop.should_sync_market_pulse(due, "2026-08-31"))
        self.assertFalse(poll_loop.should_sync_market_pulse(SATURDAY, None))

    def test_sync_market_pulse_once_isolates_exceptions(self):
        due = datetime(2026, 8, 31, 15, 40, tzinfo=BEIJING)
        module = Mock()
        module.settled_date.return_value = None
        module.sync_market_pulse.return_value = True
        self.assertTrue(poll_loop.sync_market_pulse_once(market_pulse_sync=module, now=due))
        module.sync_market_pulse.assert_called_once_with()

        module.sync_market_pulse.side_effect = RuntimeError("网络抖动")
        self.assertFalse(poll_loop.sync_market_pulse_once(market_pulse_sync=module, now=due))


class MarketPulseSyncStatusTests(unittest.TestCase):
    """验证 market_pulse_sync.py 严格识别后端真实归档状态与冷却退避，杜绝 HTTP 200 假成功。"""

    def setUp(self):
        market_pulse_sync.mark_settled(None)
        market_pulse_sync.reset_retry_state()

    def _mock_post_response(self, status_code, payload):
        resp = Mock()
        resp.status_code = status_code
        resp.json.return_value = payload
        return resp

    def test_data_not_ready_and_not_closed_do_not_mark_settled_and_enforce_backoff(self):
        t0 = datetime(2026, 12, 29, 15, 35, tzinfo=BEIJING)
        env = {"BACKEND_API_URL": "http://localhost:8080/api", "REPORT_INGEST_TOKEN": "tok"}
        with patch.dict("os.environ", env, clear=False), \
             patch.object(market_pulse_sync, "now_beijing", return_value=t0), \
             patch.object(market_pulse_sync.requests.Session, "post",
                          return_value=self._mock_post_response(200, {
                              "code": 200,
                              "data": {"saved": False, "status": "DATA_NOT_READY", "message": "行情未就绪"},
                          })) as post_mock:
            self.assertFalse(market_pulse_sync.sync_market_pulse())
            self.assertIsNone(market_pulse_sync.settled_date())
            self.assertEqual(post_mock.call_count, 1)

            # 1 分钟后 poll_loop 再次触发时，受 10 分钟退避保护不重复打后端
            with patch.object(market_pulse_sync, "now_beijing", return_value=t0 + timedelta(minutes=1)):
                self.assertFalse(market_pulse_sync.sync_market_pulse())
                self.assertEqual(post_mock.call_count, 1)

            # 11 分钟后退避期满，后端返回 SAVED -> 正确标记当日完成
            post_mock.return_value = self._mock_post_response(200, {
                "code": 200,
                "data": {"saved": True, "status": "SAVED", "message": "已定稿"},
            })
            with patch.object(market_pulse_sync, "now_beijing", return_value=t0 + timedelta(minutes=11)):
                self.assertTrue(market_pulse_sync.sync_market_pulse())
                self.assertEqual(market_pulse_sync.settled_date(), "2026-12-29")
                self.assertEqual(post_mock.call_count, 2)

    def test_already_finalized_and_non_trading_day_converge_without_retry(self):
        t0 = datetime(2026, 12, 29, 15, 38, tzinfo=BEIJING)
        env = {"BACKEND_API_URL": "http://localhost:8080/api", "REPORT_INGEST_TOKEN": "tok"}
        for terminal_status in ("ALREADY_FINALIZED", "NON_TRADING_DAY"):
            market_pulse_sync.mark_settled(None)
            market_pulse_sync.reset_retry_state()
            with patch.dict("os.environ", env, clear=False), \
                 patch.object(market_pulse_sync, "now_beijing", return_value=t0), \
                 patch.object(market_pulse_sync.requests.Session, "post",
                              return_value=self._mock_post_response(200, {
                                  "code": 200,
                                  "data": {"saved": False, "status": terminal_status},
                              })):
                self.assertTrue(market_pulse_sync.sync_market_pulse())
                self.assertEqual(market_pulse_sync.settled_date(), "2026-12-29")


class PollerRuntimeStateTests(unittest.TestCase):
    """验证主循环运行态心跳区分进程存活、循环进度、最近成功任务、数据日期与异常计数。"""

    def test_tracks_loop_progress_and_resets_errors_after_clean_round(self):
        import json

        state = poll_loop.PollerRuntimeState()
        report = Mock()
        report.main.side_effect = RuntimeError("transient network error")
        pulse = Mock()
        pulse.settled_date.return_value = "2026-08-31"

        poll_loop.run_once(
            daily_report=report,
            index_pool_sync=idle_pool_sync(latest_trade_date="2026-08-31"),
            market_pulse_sync=pulse,
            runtime_state=state,
            now=MONDAY_AFTERNOON,
        )
        detail = state.format_heartbeat_detail()
        self.assertLessEqual(len(detail), poll_loop.HEARTBEAT_DETAIL_MAX)
        parsed = json.loads(detail)
        self.assertEqual(parsed["state"], "idle")
        self.assertEqual(parsed["loop"], 1)
        self.assertIsNone(parsed["lastLoopOk"])
        self.assertEqual(parsed["errCnt"], 1)
        self.assertIn("daily_report:RuntimeError", parsed["lastErr"])
        self.assertEqual(parsed["lastDataDate"], "2026-08-31")

        # 下一轮恢复正常后，更新 lastLoopOk 并清零错误计数
        report.main.side_effect = None
        poll_loop.run_once(
            daily_report=report,
            index_pool_sync=idle_pool_sync(latest_trade_date="2026-08-31"),
            market_pulse_sync=pulse,
            runtime_state=state,
            now=MONDAY_AFTERNOON + timedelta(minutes=1),
        )
        detail2 = state.format_heartbeat_detail()
        self.assertLessEqual(len(detail2), poll_loop.HEARTBEAT_DETAIL_MAX)
        parsed2 = json.loads(detail2)
        self.assertEqual(parsed2["loop"], 2)
        self.assertEqual(parsed2["lastLoopOk"], "2026-08-31T16:32:00")
        self.assertEqual(parsed2["lastTask"], "daily_report")
        self.assertEqual(parsed2["errCnt"], 0)
        self.assertNotIn("lastErr", parsed2)

    def test_heartbeat_detail_never_exceeds_column_limit_with_long_error(self):
        state = poll_loop.PollerRuntimeState()
        state.mark_task_ok("very_long_task_name_that_gets_truncated_safely", data_date="2026-12-29")
        state.mark_error("daily_report", "X" * 300)
        detail = state.format_heartbeat_detail()
        self.assertLessEqual(len(detail), poll_loop.HEARTBEAT_DETAIL_MAX)


class DockerfilePackagingTests(unittest.TestCase):
    """防止 automation/Dockerfile 漏拷贝 poll_loop / warehouse 运行时依赖脚本。"""

    def test_dockerfile_copies_all_runtime_scripts(self):
        dockerfile = (Path(__file__).parents[1] / "Dockerfile").read_text(encoding="utf-8")
        required_scripts = (
            "scripts/logging_setup.py",
            "scripts/daily_report.py",
            "scripts/etf_report.py",
            "scripts/index_pool_sync.py",
            "scripts/etf_allocation_analyst.py",
            "scripts/market_pulse_sync.py",
            "scripts/warehouse_sync.py",
            "scripts/verify_warehouse_schema.py",
        )
        for rel in required_scripts:
            self.assertIn(rel, dockerfile, f"automation/Dockerfile 缺少 {rel}")


if __name__ == "__main__":
    unittest.main()
