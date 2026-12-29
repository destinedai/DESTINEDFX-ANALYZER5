FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 BRIDGE_DB_PATH=/data/bridge.sqlite3 TRUSTED_PROXY_IPS=127.0.0.1
WORKDIR /srv/bridge
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app.py .
COPY file_bridge.py .
COPY biquote_client.py .
COPY pairing_client.py .
COPY mt5_server_catalog.py .
COPY servers_dat_import.py .
COPY catalogue_seed.py broker_proof.py .
COPY catalogue_seeds ./catalogue_seeds
COPY quantitative.py forex_rules.py forex_gate.py .
COPY host_lifecycle.py .
COPY notifications.py .
COPY discovery.py guards.py asgi.py .
RUN apt-get update && apt-get install -y --no-install-recommends gosu \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 bridge \
    && mkdir -p /data \
    && chown -R bridge:bridge /data /srv/bridge
COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh
RUN chmod 0755 /usr/local/bin/docker-entrypoint.sh
EXPOSE 8000
ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]
