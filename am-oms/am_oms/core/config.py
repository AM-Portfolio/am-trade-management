from functools import lru_cache
from pydantic import Field, computed_field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    app_name: str = Field(default="am-oms", alias="APP_NAME")
    app_env: str = Field(default="dev", alias="APP_ENV")
    app_port: int = Field(default=8080, alias="APP_PORT")
    log_level: str = Field(default="INFO", alias="LOG_LEVEL")
    mongo_uri: str = Field(default="", alias="AM_OMS_MONGO_URI")
    mongo_database: str = Field(default="am_oms", alias="AM_OMS_MONGO_DATABASE")
    mongo_host: str | None = Field(default=None, alias="AM_OMS_MONGO_HOST")
    mongo_port: int | None = Field(default=None, alias="AM_OMS_MONGO_PORT")
    mongo_user: str = Field(default="am_oms_user", alias="AM_OMS_DB_USER")
    mongo_password: str = Field(default="", alias="AM_OMS_DB_PASSWORD")
    kafka_enabled: bool = Field(default=False, alias="KAFKA_ENABLED")
    kafka_bootstrap: str = Field(default="localhost:9092", alias="KAFKA_BOOTSTRAP_SERVERS")
    kafka_username: str = Field(default="", alias="KAFKA_USERNAME")
    kafka_password: str = Field(default="", alias="KAFKA_PASSWORD")
    kafka_security: str = Field(default="PLAINTEXT", alias="KAFKA_SECURITY_PROTOCOL")
    kafka_sasl: str = Field(default="SCRAM-SHA-256", alias="KAFKA_SASL_MECHANISM")
    fills_topic: str = Field(default="am-oms-fills", alias="AM_OMS_FILLS_TOPIC")
    journal_base_url: str = Field(default="http://am-trade-management-service:8080", alias="AM_TRADE_JOURNAL_BASE_URL")
    market_base_url: str = Field(default="", alias="AM_MARKET_BASE_URL")
    market_ohlc_path: str = Field(default="/v1/market-data/ohlc", alias="AM_MARKET_OHLC_PATH")
    market_calendar_status_path: str = Field(
        default="/v1/market-calendar/status", alias="AM_MARKET_CALENDAR_STATUS_PATH"
    )
    matcher_http_timeout: float = Field(default=3.0, alias="AM_OMS_MATCHER_HTTP_TIMEOUT")
    matcher_tick_budget: float = Field(default=8.0, alias="AM_OMS_MATCHER_TICK_BUDGET")
    calendar_cache_seconds: float = Field(default=20.0, alias="AM_OMS_CALENDAR_CACHE_SECONDS")
    index_margin_pct: float = Field(default=0.12, alias="AM_OMS_INDEX_MARGIN_PCT")
    stock_margin_pct: float = Field(default=0.20, alias="AM_OMS_STOCK_MARGIN_PCT")
    model_config = SettingsConfigDict(env_file=".env", case_sensitive=False, extra="ignore")

    @computed_field  # type: ignore[prop-decorator]
    @property
    def effective_mongo_uri(self) -> str:
        if self.mongo_uri and not self.mongo_uri.startswith("<"):
            return self.mongo_uri
        host, port = self.mongo_host or "localhost", self.mongo_port or 27017
        return (
            f"mongodb://{self.mongo_user}:{self.mongo_password}@{host}:{port}/"
            f"{self.mongo_database}?authSource={self.mongo_database}"
        )


@lru_cache
def get_settings() -> Settings:
    return Settings()
