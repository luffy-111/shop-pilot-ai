import pytest

from app.core.internal_auth import InternalServiceAuth, ServiceAuthenticationError
from app.core.settings import Settings


def test_directions_are_distinct_and_repr_is_redacted():
    authentication = InternalServiceAuth(Settings("python-secret", "java-secret", "http://java.test"))
    authentication.verify_java_to_python("java-secret")
    assert authentication.python_to_java_credential() == "python-secret"
    assert "python-secret" not in repr(authentication)
    assert "java-secret" not in repr(authentication)


@pytest.mark.parametrize("supplied", [None, "", "wrong-secret", "python-secret"])
def test_python_outgoing_key_never_authenticates_java(supplied):
    authentication = InternalServiceAuth(Settings("python-secret", "java-secret", "http://java.test"))
    with pytest.raises(ServiceAuthenticationError) as error:
        authentication.verify_java_to_python(supplied)
    assert "python-secret" not in str(error.value)
    assert "java-secret" not in str(error.value)
