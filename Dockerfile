FROM python:3.12-alpine

WORKDIR /app
COPY assets ./assets
COPY server ./server

ENV HOST=0.0.0.0 \
    PORT=8787 \
    DATA_DIR=/data \
    PYTHONUNBUFFERED=1

VOLUME ["/data"]
EXPOSE 8787

CMD ["python3", "server/freellm_server.py"]
