from fastapi import APIRouter

router = APIRouter(prefix="/internal", tags=["internal"])


@router.get("/health")
async def health() -> dict[str, str]:
    return {"status": "ok"}
