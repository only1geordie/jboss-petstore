package com.acme.petshop.jms;

import javax.ejb.ActivationConfigProperty;
import javax.ejb.MessageDriven;
import javax.jms.JMSException;
import javax.jms.Message;
import javax.jms.MessageListener;
import javax.jms.TextMessage;
import java.util.logging.Logger;

/**
 * JBoss MDB listening on the HornetQ queue configured in standalone.xml.
 *
 * Migration target: Amazon SQS via the AWS SDK (Lambda SQS trigger OR
 * ECS task polling). @MessageDriven + activationConfig will not survive
 * the move off the JBoss container — needs a rewrite to an SQS consumer
 * loop or a JMS-over-SQS bridge.
 */
@MessageDriven(activationConfig = {
    @ActivationConfigProperty(propertyName = "destinationType",
                              propertyValue = "javax.jms.Queue"),
    @ActivationConfigProperty(propertyName = "destination",
                              propertyValue = "java:/jms/queue/OrderProcessingQueue"),
    @ActivationConfigProperty(propertyName = "acknowledgeMode",
                              propertyValue = "Auto-acknowledge")
})
public class OrderProcessingMDB implements MessageListener {

    private static final Logger log = Logger.getLogger(OrderProcessingMDB.class.getName());

    @Override
    public void onMessage(Message message) {
        try {
            if (message instanceof TextMessage) {
                TextMessage tm = (TextMessage) message;
                log.info("Processing order: " + tm.getText());
                // TODO: call external payment service via JBoss-bound JAX-WS client
            }
        } catch (JMSException e) {
            log.severe("JMS failure: " + e.getMessage());
        }
    }
}
