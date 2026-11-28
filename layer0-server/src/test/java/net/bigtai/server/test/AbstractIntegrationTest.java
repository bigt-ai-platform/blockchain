package net.bigtai.server.test;

import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockitoTestExecutionListener;
import org.springframework.test.context.TestExecutionListeners;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.support.DependencyInjectionTestExecutionListener;

import net.bigtai.layer0.server.Layer0ServerStart;

/**
 * L0 integration harness: boots the Layer 0 server and inherits the shared
 * wallet/block/reward helpers from {@link AbstractServerIntegrationTest}.
 */
@ExtendWith(SpringExtension.class)
@SpringBootTest(classes = Layer0ServerStart.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "server.net=Test", "service.schedule.initsync=false", "server.runKafkaStream=false",
				"spring.main.allow-circular-references=true" })
@TestExecutionListeners(value = { DependencyInjectionTestExecutionListener.class, MockitoTestExecutionListener.class })
public abstract class AbstractIntegrationTest extends AbstractServerIntegrationTest {
}
