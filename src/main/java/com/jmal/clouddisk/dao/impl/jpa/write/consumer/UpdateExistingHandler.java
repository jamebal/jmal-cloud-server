package com.jmal.clouddisk.dao.impl.jpa.write.consumer;

import com.jmal.clouddisk.config.jpa.RelationalDataSourceCondition;
import com.jmal.clouddisk.dao.impl.jpa.write.IDataOperationHandler;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Conditional(RelationalDataSourceCondition.class)
public class UpdateExistingHandler implements IDataOperationHandler<UserOperation.UpdateExisting, Boolean> {

    private final EntityManager entityManager;

    @Override
    public Boolean handle(UserOperation.UpdateExisting operation) {
        var builder = entityManager.getCriteriaBuilder();
        var update = builder.createCriteriaUpdate(ConsumerDO.class);
        var consumer = update.from(ConsumerDO.class);
        var target = builder.equal(consumer.get("id"), operation.userId());
        if (operation.expectedPasswordHash() != null) {
            target = builder.and(target, builder.equal(consumer.get("password"), operation.expectedPasswordHash()));
        }
        operation.update().getOperations().forEach((field, value) -> update.set(consumer.get(field), value));
        return entityManager.createQuery(update.where(target)).executeUpdate() > 0;
    }
}
