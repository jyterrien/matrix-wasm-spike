package spike.quarkus.olm;

import io.quarkus.test.junit.QuarkusIntegrationTest;

/** Rejoue les mêmes tests contre l'exécutable natif (-Dnative) ou le jar packagé. */
@QuarkusIntegrationTest
class OlmResourceIT extends OlmResourceTest {
}
