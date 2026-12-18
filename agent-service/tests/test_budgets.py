import asyncio
import dataclasses
import json
import unittest
from unittest.mock import AsyncMock, MagicMock, patch
from fastapi import HTTPException
import httpx
from langchain_core.messages import AIMessage, ToolMessage
import openai
from app import main
from app.config import Settings


class Connection:
    def __init__(self, disconnected=False): self.disconnected=disconnected
    async def is_disconnected(self): return self.disconnected


def request(subject="a"*36):
    return main.ChatRequest(subjectId=subject,serviceContext="x"*64,username="user",displayName="User",message="Hello")


class AgentBudgets(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        main._agent_slots=asyncio.Semaphore(4)
        main._active_subjects=set()
        main._active_subjects_lock=asyncio.Lock()
        main._waiting_count=0

    async def test_duplicate_subject_rejected_without_starting_model(self):
        release=asyncio.Event()
        async def work(_):
            await release.wait()
            return main.ChatResponse(reply="test")
        with patch.object(main,"_run_chat",work):
            active=asyncio.create_task(main.chat(request(),Connection()))
            await asyncio.sleep(.01)
            with self.assertRaises(HTTPException) as error: await main.chat(request(),Connection())
            self.assertEqual(error.exception.status_code,429)
            release.set();await active
        self.assertEqual(main._active_subjects,set())

    async def test_disconnect_cancels_model_and_releases_capacity(self):
        finished=asyncio.Event()
        async def work(_):
            try: await asyncio.Event().wait()
            finally: finished.set()
        with patch.object(main,"_run_chat",work):
            with self.assertRaises(HTTPException) as error: await main.chat(request(),Connection(True))
        self.assertEqual(error.exception.status_code,499)
        self.assertTrue(finished.is_set())
        self.assertEqual(main._agent_slots._value,4)
        self.assertEqual(main._active_subjects,set())

    async def test_full_queue_refuses_before_model(self):
        main._waiting_count=8
        with patch.object(main,"_run_chat",AsyncMock()) as work:
            with self.assertRaises(HTTPException) as error: await main.chat(request(),Connection())
        self.assertEqual(error.exception.status_code,429)
        work.assert_not_called()

    async def test_cancel_queued_request_returns_its_budget(self):
        main._agent_slots=asyncio.Semaphore(0)
        pending=asyncio.create_task(main.chat(request(),Connection()))
        await asyncio.sleep(.01)
        pending.cancel()
        with self.assertRaises(asyncio.CancelledError): await pending
        self.assertEqual(main._waiting_count,0)
        self.assertEqual(main._active_subjects,set())

    async def test_memory_is_explicitly_isolated(self):
        self.assertIn("不会被保存",await main.recall_memories("a"*36,"private text"))
        self.assertFalse(hasattr(main,"remember_exchange"))

    async def test_mcp_tools_are_cached_and_failures_are_not_cached(self):
        main._invalidate_mcp_tools_cache()
        self.addCleanup(main._invalidate_mcp_tools_cache)

        class FakeTool:
            def __init__(self, name):
                self.name = name
                self.ainvoke = AsyncMock(return_value={"ok": True})

        fake_tools = [
            FakeTool("recommend_local_foods"),
            FakeTool("recommend_from_recent_history"),
            FakeTool("switch_background_music"),
        ]
        client_instance = AsyncMock()
        client_instance.get_tools = AsyncMock(side_effect=[RuntimeError("connect failed"), fake_tools])

        with patch.object(main, "MultiServerMCPClient", return_value=client_instance) as client_cls:
            with self.assertRaises(RuntimeError):
                await main.build_tools(request())
            tools_first = await main.build_tools(request())
            tools_second = await main.build_tools(request())

        self.assertEqual(len(tools_first), 4)
        self.assertEqual(len(tools_second), 4)
        self.assertEqual(client_cls.call_count, 2)
        self.assertEqual(client_instance.get_tools.await_count, 2)

    async def test_mcp_get_tools_timeout_does_not_cache(self):
        main._invalidate_mcp_tools_cache()
        self.addCleanup(main._invalidate_mcp_tools_cache)
        client_instance = AsyncMock()
        client_instance.get_tools = AsyncMock(side_effect=TimeoutError("discovery timed out"))
        with patch.object(main, "MultiServerMCPClient", return_value=client_instance):
            with self.assertRaises(TimeoutError):
                await main.build_tools(request())
        self.assertIsNone(main._cached_mcp_tools)

    async def test_value_error_preserves_mcp_cache_while_transport_error_invalidates(self):
        main._invalidate_mcp_tools_cache()
        self.addCleanup(main._invalidate_mcp_tools_cache)

        class FakeTool:
            def __init__(self, name, side_effect):
                self.name = name
                self.ainvoke = AsyncMock(side_effect=side_effect)

        value_tool = FakeTool("recommend_local_foods", ValueError("bad arg"))
        net_tool = FakeTool("recommend_from_recent_history", httpx.ConnectError("refused"))
        switch_tool = FakeTool("switch_background_music", None)
        client_instance = AsyncMock()
        client_instance.get_tools = AsyncMock(return_value=[value_tool, net_tool, switch_tool])

        with patch.object(main, "MultiServerMCPClient", return_value=client_instance):
            tools = await main.build_tools(request())
            by_name = {t.name: t for t in tools}
            with self.assertRaises(ValueError):
                await by_name["recommend_local_foods"].ainvoke({"province": "湖北", "city": "", "limit": 5})
            self.assertIsNotNone(main._cached_mcp_tools)

            with self.assertRaises(httpx.ConnectError):
                await by_name["recommend_from_recent_history"].ainvoke({"province": "", "city": "", "limit": 5})
            self.assertIsNone(main._cached_mcp_tools)

    async def test_exception_group_invalidation_checks_nested_exceptions(self):
        main._invalidate_mcp_tools_cache()
        self.addCleanup(main._invalidate_mcp_tools_cache)

        class FakeTool:
            def __init__(self, name, side_effect):
                self.name = name
                self.ainvoke = AsyncMock(side_effect=side_effect)

        val_group_tool = FakeTool(
            "recommend_local_foods",
            ExceptionGroup("validation", [ValueError("bad param")]),
        )
        net_group_tool = FakeTool(
            "recommend_from_recent_history",
            ExceptionGroup("mcp", [ExceptionGroup("nested", [httpx.ConnectError("reset")])]),
        )
        switch_tool = FakeTool("switch_background_music", None)
        client_instance = AsyncMock()
        client_instance.get_tools = AsyncMock(return_value=[val_group_tool, net_group_tool, switch_tool])

        with patch.object(main, "MultiServerMCPClient", return_value=client_instance):
            tools = await main.build_tools(request())
            by_name = {t.name: t for t in tools}
            with self.assertRaises(ExceptionGroup):
                await by_name["recommend_local_foods"].ainvoke({"province": "湖北", "city": "", "limit": 5})
            self.assertIsNotNone(main._cached_mcp_tools)

            with self.assertRaises(ExceptionGroup):
                await by_name["recommend_from_recent_history"].ainvoke({"province": "", "city": "", "limit": 5})
            self.assertIsNone(main._cached_mcp_tools)

    async def test_openai_timeout_maps_to_503_and_client_is_reused(self):
        main._chat_models.clear()
        self.addCleanup(main._chat_models.clear)
        cfg = dataclasses.replace(Settings(), openai_api_key="test-model-credential-" * 2,
                                  openai_base_url="https://provider.example/v1", model="test-model")
        agent_instance = MagicMock()
        agent_instance.ainvoke = AsyncMock(side_effect=openai.APITimeoutError(request=httpx.Request("POST", "https://provider.example/v1")))
        with patch.object(main, "settings", cfg), \
             patch.object(main, "build_tools", AsyncMock(return_value=[])), \
             patch.object(main, "ChatOpenAI", side_effect=lambda **kw: MagicMock(kw=kw)) as chat_cls, \
             patch.object(main, "create_agent", return_value=agent_instance):
            with self.assertRaises(HTTPException) as err1:
                await main._run_chat(request())
            self.assertEqual(err1.exception.status_code, 503)
            self.assertEqual(err1.exception.headers.get("Retry-After"), "2")
            with self.assertRaises(HTTPException):
                await main._run_chat(request())
            self.assertEqual(chat_cls.call_count, 1)

    async def test_budget_and_recursion_errors_return_readable_response_and_last_tool_wins(self):
        main._chat_models.clear()
        self.addCleanup(main._chat_models.clear)
        cfg = dataclasses.replace(Settings(), openai_api_key="test-model-credential-" * 2,
                                  openai_base_url="https://provider.example/v1", model="test-model")
        for exc in (ValueError("tool call budget exhausted"), main.GraphRecursionError("recursion limit")):
            agent_instance = MagicMock()
            agent_instance.ainvoke = AsyncMock(side_effect=exc)
            with patch.object(main, "settings", cfg), \
                 patch.object(main, "build_tools", AsyncMock(return_value=[])), \
                 patch.object(main, "ChatOpenAI", return_value=MagicMock()), \
                 patch.object(main, "create_agent", return_value=agent_instance):
                resp = await main._run_chat(request())
                self.assertTrue(resp.reply.startswith("博士"))

        messages = [
            ToolMessage(content=json.dumps({
                "client_action": {"type": "SWITCH_MUSIC", "query": "first"},
                "comment_draft": {"foodId": 1, "foodName": "一", "content": "旧草稿"},
            }), tool_call_id="1"),
            ToolMessage(content=json.dumps({
                "client_action": {"type": "SWITCH_MUSIC", "query": "second"},
                "comment_draft": {"foodId": 2, "foodName": "二", "content": "新草稿"},
            }), tool_call_id="2"),
            AIMessage(content="完成。"),
        ]
        agent_ok = MagicMock()
        agent_ok.ainvoke = AsyncMock(return_value={"messages": messages})
        with patch.object(main, "settings", cfg), \
             patch.object(main, "build_tools", AsyncMock(return_value=[])), \
             patch.object(main, "ChatOpenAI", return_value=MagicMock()), \
             patch.object(main, "create_agent", return_value=agent_ok):
            resp = await main._run_chat(request())
            self.assertIsNotNone(resp.clientAction)
            self.assertEqual(resp.clientAction.query, "second")
            self.assertIsNotNone(resp.commentDraft)
            self.assertEqual(resp.commentDraft.foodId, 2)
            self.assertEqual(resp.commentDraft.content, "新草稿")


if __name__=="__main__": unittest.main()
