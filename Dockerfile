FROM python:3.11-slim

# System deps for yt-dlp: ffmpeg for merging, curl for healthchecks
RUN apt-get update && apt-get install -y --no-install-recommends \
      ffmpeg curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*

# Install latest yt-dlp (small Python script that updates itself)
RUN curl -L https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp \
      -o /usr/local/bin/yt-dlp \
    && chmod a+rx /usr/local/bin/yt-dlp

WORKDIR /app

# Install Python deps first (better caching)
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

# Copy app
COPY app.py .

ENV PORT=8080 \
    PYTHONUNBUFFERED=1 \
    ALLOW_NO_AUTH=0

EXPOSE 8080

# Healthcheck
HEALTHCHECK --interval=30s --timeout=5s --retries=3 \
  CMD curl -fsS http://localhost:${PORT}/health || exit 1

# Use gunicorn for production (2 workers, 4 threads each)
CMD ["gunicorn", "-w", "2", "-k", "gthread", "--threads", "4", \
     "-b", "0.0.0.0:8080", "--timeout", "120", "--access-logfile", "-", \
     "app:app"]
