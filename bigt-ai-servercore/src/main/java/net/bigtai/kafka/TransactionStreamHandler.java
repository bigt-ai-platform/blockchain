package net.bigtai.kafka;

import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.kstream.KStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.MempoolService;

@Service
public class TransactionStreamHandler extends AbstractStreamHandler {

    private static final Logger log = LoggerFactory.getLogger(TransactionStreamHandler.class);

    @Autowired
    MempoolService mempoolService;

    @Autowired
    NetworkParameters networkParameters;

    @Override
    protected String topic() {
        return kafkaConfiguration.getTransactionTopic();
    }

    @Override
    protected void process(KStream<String, byte[]> stream) {
        stream.foreach((key, bytes) -> {
            if (foreignChainRecord(key)) return;
            if (!recordWithinBound(bytes)) {
                log.warn("Kafka transaction record dropped: payload out of bounds ({})",
                        bytes == null ? -1 : bytes.length);
                return;
            }
            try {
                Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(bytes);
                mempoolService.submitTransaction(tx);
                log.debug("Transaction from kafka added to mempool");
            } catch (Exception e) {
                log.debug("Failed to process kafka transaction", e);
            }
        });
    }
}
