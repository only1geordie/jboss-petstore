package com.acme.petshop.ejb;

import com.acme.petshop.entity.OrderLine;
import com.acme.petshop.entity.Pet;
import com.acme.petshop.util.MongoAuditStore;

import javax.annotation.Resource;
import javax.ejb.Stateless;
import javax.ejb.TransactionAttribute;
import javax.ejb.TransactionAttributeType;
import javax.inject.Inject;
import javax.jms.ConnectionFactory;
import javax.jms.JMSContext;
import javax.jms.Queue;
import javax.persistence.EntityManager;
import javax.persistence.PersistenceContext;
import java.util.List;

/**
 * Main order workflow EJB.
 *
 * Intentionally riddled with JBoss-EAP primitives:
 *   • @Resource(lookup = "java:jboss/...") for DataSource, ConnectionFactory, Queue
 *   • Container-managed transactions
 *   • JPA unit bound to the same JNDI datasource
 *   • CDI-injected MongoDB audit trail (Mongo 3.4, not DocumentDB-compatible)
 *
 * Every lookup needs replacement with env-driven config on Fargate.
 */
@Stateless
public class OrderService {

    @PersistenceContext(unitName = "order-service-pu")
    private EntityManager em;

    @Resource(lookup = "java:jboss/datasources/AppDS")
    private javax.sql.DataSource appDs;

    @Resource(lookup = "java:/jms/ConnectionFactory")
    private ConnectionFactory jmsCf;

    @Resource(lookup = "java:/jms/queue/OrderProcessingQueue")
    private Queue orderQueue;

    @Resource(lookup = "java:jboss/mail/Default")
    private javax.mail.Session mailSession;

    @Inject
    private MongoAuditStore audit;

    @TransactionAttribute(TransactionAttributeType.REQUIRED)
    public Long placeOrder(List<OrderLine> items) {
        long total = 0;
        for (OrderLine line : items) {
            Pet pet = em.find(Pet.class, line.getPetId());
            if (pet == null) throw new IllegalArgumentException("Unknown pet: " + line.getPetId());
            em.persist(line);
            total += line.getQuantity();
        }

        // Enqueue for downstream payment + fulfilment.
        try (JMSContext ctx = jmsCf.createContext()) {
            ctx.createProducer().send(orderQueue, "ORDER_PLACED:" + total);
        }

        audit.record("order.placed", Long.toString(total));
        return total;
    }
}
