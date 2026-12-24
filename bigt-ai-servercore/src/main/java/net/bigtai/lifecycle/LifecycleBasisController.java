package net.bigtai.lifecycle;

import java.sql.SQLException;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.context.ApplicationContext;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.kafka.AbstractStreamHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;

public abstract class LifecycleBasisController {
    private static final Logger log = LoggerFactory.getLogger(LifecycleBasisController.class);
    protected static final String BlockStreamHandler_STREAM_HDL = "blockStreamHandler";
    protected static final String DATABASE_NAME = "database";

    private final ApplicationContext appContext;

    /** Optional: when Kafka is disabled, readiness must not require a consumer. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    protected ServerConfiguration serverConfiguration;

    protected LifecycleBasisController(ApplicationContext appContext) {
        this.appContext = appContext;
    }

    public LifecycleStatus checkStatus() {
        StatusCollector statusCollector = new StatusCollector();
        try {
            checkDefault(statusCollector);
            checkDataStore(statusCollector);
            checkKafka(statusCollector);
            checkConnectConfiguration(statusCollector);
            return buildLifecycleStatus(statusCollector);
        } catch (Exception exp) {
            log.error("Liveness/Readiness Check failed:" + exp.getMessage(), exp);
            statusCollector.setFailedMessage("Liveness/Readiness Check failed:" + exp.getMessage());
            return buildLifecycleStatus(statusCollector);
        }
    }

    public LifecycleStatus afterStartContainer() {
        StatusCollector statusCollector = new StatusCollector();
        statusCollector.setOkMessage("afterStartContainer");
        return buildLifecycleStatus(statusCollector);
    }

    private StatusCollector checkDefault(StatusCollector status) {
        status.setOkMessage("default");
        return status;
    }

    /**
     * A missing/no-op connect handler is a local deployment error that cannot
     * resolve by retrying the queue; surface it as not-ready instead of an
     * endless silent deferral.
     */
    private StatusCollector checkConnectConfiguration(StatusCollector status) {
        if (net.bigtai.server.service.base.ConnectConfigurationHealth.hasFailures()) {
            String summary = net.bigtai.server.service.base.ConnectConfigurationHealth.summary();
            log.error("connect configuration failure: {}", summary);
            status.setFailedMessage("connect-config(" + summary + ")");
        } else {
            status.setOkMessage("connect-config");
        }
        return status;
    }

    private StatusCollector checkDataStore(StatusCollector status) {

        try {
            BlockStoreInterface repository = findStore();
            try {
            // only a generic access-test ...
            if (repository == null) {
                status.setFailedMessage(DATABASE_NAME);
            } else {
                repository.getSettingValue("version");
                status.setOkMessage(DATABASE_NAME);
            }
            }finally {
                repository.close(); 
            }
        } catch (Exception e) {
            log.error("database is down:" + e.getMessage(), e);
            status.setFailedMessage(DATABASE_NAME);
        }
        return status;
    }

    private StatusCollector checkKafka(StatusCollector status) {
        if (serverConfiguration != null && !serverConfiguration.getRunKafkaStream()) {
            status.setOkMessage("kafka(disabled)");
            return status;
        }
        try {
            final StringBuilder st = new StringBuilder();
            final AbstractStreamHandler blockStreamHandler = findKafka(BlockStreamHandler_STREAM_HDL);
            if (blockStreamHandler == null || !blockStreamHandler.isRunning()) {
                log.debug("checkKafka: OUT-ERR1");
                st.append(BlockStreamHandler_STREAM_HDL);
            }
            if (st.length() > 0) {
                log.warn("Kafka ndown:" + st.toString());
                status.setFailedMessage("Kafka(" + st.toString() + ")");
            } else {
                status.setOkMessage("kafka");
            }
        } catch (Exception e) {
            log.error("Kafka down:" + e.getMessage(), e);
            status.setFailedMessage("kafka");
        }
        return status;
    }

    private AbstractStreamHandler findKafka(String beanName) {
        AbstractStreamHandler bean = (AbstractStreamHandler) appContext.getBean(beanName);
        if (bean == null) {
            log.error(beanName + " - bean not found");
        }
        return bean;
    }

    private BlockStoreInterface findStore() throws BeansException, BlockStoreException, SQLException {
        // By name: two pools exist since the consensus-path split
        // (StoreService: "dataSource" for submit/API, "posDataSource" for
        // consensus duty) and a type lookup is ambiguous. Readiness probes
        // the primary submit/API pool.
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore( appContext.getBean(NetworkParameters.class),
                appContext.getBean("dataSource", DataSource.class).getConnection());

        return store;
    }

    private LifecycleStatus buildLifecycleStatus(StatusCollector collected) {
        LifecycleStatus lifecycleStatus;
        if (collected.isStatus()) {
            lifecycleStatus = new LifecycleStatus(LifecycleStatus.STATUS_OK,
                    "OK:" + collected.getOkMessage().toString());
        } else {
            lifecycleStatus = new LifecycleStatus(LifecycleStatus.STATUS_NOTOK,
                    "OK:" + collected.getOkMessage().toString() + ";NOT_OK:" + collected.getFailedMessage().toString());
        }
        log.debug(lifecycleStatus.getStatusText());
        return lifecycleStatus;
    }
}
