# AICall Python 3.13 Stateless Voice Runtime (FastAPI + Uvicorn + NumPy VAD/WAV)
FROM python:3.13-slim
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
COPY pyproject.toml ./
RUN pip install --no-cache-dir \
    "fastapi>=0.115.0,<0.116" \
    "uvicorn[standard]>=0.32.0,<0.35" \
    "httpx>=0.27.0,<0.29" \
    "websockets>=12.0,<15" \
    "pydantic>=2.9.0,<3" \
    "numpy>=2.0.0,<3"
COPY app ./app
RUN mkdir -p /app/var/recordings /app/var/voices /app/var/script_audio \
    && useradd -m -u 10001 aicall \
    && chown -R aicall:aicall /app
USER aicall
EXPOSE 8090
CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8090"]
