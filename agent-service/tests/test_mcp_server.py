import asyncio
import unittest

from app import mcp_server


class McpServerHttpClientLifecycleTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        await mcp_server.close_http_client()

    async def asyncTearDown(self):
        await mcp_server.close_http_client()

    async def test_mcp_session_lifespan_does_not_close_shared_http_client(self):
        client = mcp_server._get_http_client()
        self.assertFalse(client.is_closed)

        async def run_session():
            async with mcp_server.mcp._mcp_server.lifespan(mcp_server.mcp._mcp_server):
                self.assertIs(mcp_server._get_http_client(), client)

        await asyncio.gather(run_session(), run_session())
        self.assertFalse(client.is_closed)
        self.assertIs(mcp_server._get_http_client(), client)

    async def test_asgi_process_lifespan_closes_shared_http_client_on_shutdown(self):
        app = mcp_server.create_asgi_app()
        async with app.router.lifespan_context(app):
            client = mcp_server._get_http_client()
            async with mcp_server.mcp._mcp_server.lifespan(mcp_server.mcp._mcp_server):
                self.assertFalse(client.is_closed)
            # Exiting an individual MCP session must keep the shared pool alive.
            self.assertFalse(client.is_closed)

        # Exiting the process-level ASGI lifespan closes the shared client cleanly.
        self.assertTrue(client.is_closed)
        self.assertIsNone(mcp_server._http_client)


if __name__ == "__main__":
    unittest.main()
