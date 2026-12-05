package spike.quarkus;

import io.quarkus.test.junit.QuarkusIntegrationTest;

/** Rejoue les mêmes tests contre l'exécutable natif (profil -Dnative) ou le jar packagé. */
@QuarkusIntegrationTest
class CryptoResourceIT extends CryptoResourceTest {
}
