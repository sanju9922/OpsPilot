FROM python:3.13-slim
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
# Copy only the backend package; SQLite's persistent location is mounted by Compose.
COPY app ./app
ENV OPSPILOT_DB_PATH=/data/opspilot.db
EXPOSE 8000
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000"]
