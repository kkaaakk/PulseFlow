"""Environment-backed service configuration."""

from typing import Literal

from pydantic import Field, HttpUrl, SecretStr, field_validator, model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class AgentSettings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore", hide_input_in_errors=True)

    pulseflow_agent_env: Literal["development", "test", "production"] = "development"
    pulseflow_agent_host: str = "127.0.0.1"
    pulseflow_agent_port: int = Field(default=8001, ge=1, le=65535)
    pulseflow_agent_model: str = "test"
    pulseflow_agent_api_key: SecretStr | None = None
    pulseflow_agent_base_url: HttpUrl | None = None
    pulseflow_java_base_url: HttpUrl
    pulseflow_agent_internal_token: SecretStr | None = None
    pulseflow_agent_database_url: SecretStr | None = None
    pulseflow_agent_otel_endpoint: HttpUrl | None = None
    pulseflow_agent_max_model_requests: int = Field(default=8, ge=1)
    pulseflow_agent_max_tool_calls: int = Field(default=12, ge=0)
    pulseflow_agent_max_input_tokens: int = Field(default=12000, ge=1)
    pulseflow_agent_max_output_tokens: int = Field(default=4000, ge=1, le=32000)
    pulseflow_agent_run_timeout_seconds: float = Field(default=90, gt=0, le=110)
    pulseflow_agent_max_concurrency: int = Field(default=4, ge=1, le=32)
    pulseflow_agent_runs_per_minute: int = Field(default=20, ge=1, le=1000)
    pulseflow_agent_http_connections: int = Field(default=16, ge=1, le=100)
    pulseflow_agent_db_pool_size: int = Field(default=5, ge=1, le=30)
    pulseflow_agent_max_cost_usd: float = Field(default=0.5, gt=0)

    # 将可选环境配置中的空字符串归一为 None，便于后续 URL 和 SecretStr 校验。
    @field_validator(
        "pulseflow_agent_api_key",
        "pulseflow_agent_base_url",
        "pulseflow_agent_otel_endpoint",
        mode="before",
    )
    @classmethod
    def empty_optional_setting(cls, value: object) -> object:
        return None if value == "" else value

    # 判断当前模型名是否为离线 test 模型。
    @property
    def is_test_model(self) -> bool:
        return self.pulseflow_agent_model == "test"

    # 要求配置独立 Agent 数据库；生产环境限制 MySQL schema、用户和真实模型，
    # 并校验模型凭据及内部令牌。
    @model_validator(mode="after")
    def validate_real_model(self) -> "AgentSettings":
        database_url = (
            self.pulseflow_agent_database_url.get_secret_value()
            if self.pulseflow_agent_database_url
            else ""
        )
        if not database_url:
            raise ValueError("Agent database URL is required")
        if self.pulseflow_agent_env == "production":
            from sqlalchemy.engine import make_url

            try:
                database = make_url(database_url)
            except Exception:
                raise ValueError("invalid Agent database URL") from None
            if (
                database.drivername != "mysql+asyncmy"
                or database.database != "pulseflow_agent"
                or database.username in (None, "root")
            ):
                raise ValueError("production requires a dedicated Agent MySQL schema and user")
        if self.is_test_model:
            if self.pulseflow_agent_env == "production":
                raise ValueError("production requires a real model")
            return self
        if not self.pulseflow_agent_model.startswith("openai:"):
            raise ValueError("unsupported model provider")
        if (
            not self.pulseflow_agent_api_key
            or not self.pulseflow_agent_api_key.get_secret_value().strip()
        ):
            raise ValueError("real model API key is required")
        if self.pulseflow_agent_env == "production" and (
            not self.pulseflow_agent_internal_token
            or not self.pulseflow_agent_internal_token.get_secret_value()
        ):
            raise ValueError("production requires internal token")
        return self
