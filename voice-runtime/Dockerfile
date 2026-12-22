# AICall Python 3.13 Stateless Voice Runtime (FastAPI + Uvicorn + NumPy VAD/WAV)
FROM python:3.13-slim
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
COPY pyproject.toml ./
RUN pip install --no-cache-dir fastapi uvicorn[standard] httpx websockets pydantic numpy
COPY app ./app
RUN mkdir -p /app/var/recordings /app/var/voices /app/var/script_audio \
    && useradd -m -u 10001 aicall \
    && chown -R aicall:aicall /app
USER aicall
EXPOSE 8090
CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8090"]
