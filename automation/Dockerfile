FROM python:3.11-slim

WORKDIR /app

ENV TZ=Asia/Shanghai \
    PYTHONUNBUFFERED=1 \
    PYTHONIOENCODING=UTF-8 \
    MODE=poll \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    PIP_DEFAULT_TIMEOUT=120 \
    PIP_RETRIES=10

COPY requirements.txt .
# 腾讯云机器访问 pypi.org 经常超时；按国内镜像依次重试。
RUN pip install --no-cache-dir \
      -i https://mirrors.cloud.tencent.com/pypi/simple \
      --trusted-host mirrors.cloud.tencent.com \
      -r requirements.txt \
    || pip install --no-cache-dir \
      -i https://pypi.tuna.tsinghua.edu.cn/simple \
      --trusted-host pypi.tuna.tsinghua.edu.cn \
      -r requirements.txt \
    || pip install --no-cache-dir \
      -i https://mirrors.aliyun.com/pypi/simple \
      --trusted-host mirrors.aliyun.com \
      -r requirements.txt

COPY scripts/logging_setup.py scripts/logging_setup.py
COPY scripts/daily_report.py scripts/daily_report.py
COPY scripts/etf_report.py scripts/etf_report.py
COPY scripts/index_pool_sync.py scripts/index_pool_sync.py
COPY scripts/etf_allocation_analyst.py scripts/etf_allocation_analyst.py
COPY scripts/market_pulse_sync.py scripts/market_pulse_sync.py
COPY scripts/warehouse_sync.py scripts/warehouse_sync.py
COPY scripts/verify_warehouse_schema.py scripts/verify_warehouse_schema.py
COPY warehouse/ warehouse/
COPY poll_loop.py .
COPY warehouse_worker.py .

CMD ["python", "-u", "poll_loop.py"]
