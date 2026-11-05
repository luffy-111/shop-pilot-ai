from fastapi import FastAPI

app = FastAPI(
    title="ShopPilot AI Agent Service",
    description="AI Agent service for ShopPilot AI",
    version="0.1.0",
)


@app.get("/health", tags=["Health"])
async def health_check():
    return {"status": "UP"}
