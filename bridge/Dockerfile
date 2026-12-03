FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 BRIDGE_DB_PATH=/data/bridge.sqlite3 TRUSTED_PROXY_IPS=127.0.0.1
WORKDIR /srv/bridge
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
COPY pairing_client.py .
COPY mt5_server_catalog.py .
COPY quantitative.py .
COPY host_lifecycle.py .
RUN useradd --system --uid 10001 bridge && mkdir -p /data && chown -R bridge:bridge /data /srv/bridge
USER bridge
EXPOSE 8000
CMD ["sh", "-c", "exec uvicorn app:app --host 0.0.0.0 --port \"${PORT:-8000}\" --proxy-headers --forwarded-allow-ips \"${TRUSTED_PROXY_IPS:-127.0.0.1}\""]
