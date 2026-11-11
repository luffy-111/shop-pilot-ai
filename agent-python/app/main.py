from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI

from app.internal_auth import InternalServiceAuth
from app.p01_client import P01Client
from app.settings import Settings


@asynccontextmanager
async def lifespan(app: FastAPI):
    settings = Settings.from_env()
    authentication = InternalServiceAuth(settings)
    async with httpx.AsyncClient(
        base_url=settings.java_internal_base_url,
        transport=httpx.AsyncHTTPTransport(retries=0, trust_env=False),
        trust_env=False,
        follow_redirects=False,
    ) as client:
        app.state.p01_client = P01Client(client, authentication)
        app.state.internal_auth = authentication
        try:
            yield
        finally:
            del app.state.p01_client
            del app.state.internal_auth


app = FastAPI(
    title="ShopPilot AI Agent Service",
    description="AI Agent service for ShopPilot AI",
    version="0.1.0",
    lifespan=lifespan,
)


@app.get("/health", tags=["Health"])
async def health_check():
    return {"status": "UP"}
