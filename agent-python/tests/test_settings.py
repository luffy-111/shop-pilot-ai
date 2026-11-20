import pytest

from app.core.settings import ConfigurationError, Settings


KEYS = {"python_to_java_service_key": "python-secret", "java_to_python_service_key": "java-secret"}


@pytest.mark.parametrize("name", list(KEYS))
@pytest.mark.parametrize("invalid", [None, "", " ", "\t"])
def test_keys_must_be_nonblank(name, invalid):
    with pytest.raises(ConfigurationError) as error:
        Settings(**{**KEYS, name: invalid, "java_internal_base_url": "http://java.test"})
    assert "python-secret" not in str(error.value)
    assert "java-secret" not in str(error.value)


def test_keys_must_differ():
    with pytest.raises(ConfigurationError) as error:
        Settings("same-secret", "same-secret", "http://java.test")
    assert "same-secret" not in str(error.value)


def test_settings_are_loaded_without_exposing_keys(configured_environment):
    settings = Settings.from_env()
    assert settings.java_internal_base_url == "http://java.test"
    assert "unit-python-to-java" not in repr(settings)
    assert "unit-java-to-python" not in repr(settings)


@pytest.mark.parametrize("url", ["", "file:///tmp/java", "http://user:password@java.test", "http://java.test?token=x", "http://java.test/#x", "http://java.test:0", "http://java.test/path"])
def test_java_origin_is_configuration_not_user_input(url):
    with pytest.raises(ConfigurationError) as error:
        Settings(**KEYS, java_internal_base_url=url)
    assert "password" not in str(error.value)
    assert "token=x" not in str(error.value)
