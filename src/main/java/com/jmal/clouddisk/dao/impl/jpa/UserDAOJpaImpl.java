package com.jmal.clouddisk.dao.impl.jpa;

import cn.hutool.core.convert.Convert;
import com.jmal.clouddisk.config.jpa.DataSourceProperties;
import com.jmal.clouddisk.config.jpa.RelationalDataSourceCondition;
import com.jmal.clouddisk.dao.DataSourceType;
import com.jmal.clouddisk.dao.IUserDAO;
import com.jmal.clouddisk.dao.impl.jpa.repository.UserRepository;
import com.jmal.clouddisk.dao.impl.jpa.write.IWriteService;
import com.jmal.clouddisk.dao.impl.jpa.write.consumer.UserOperation;
import com.jmal.clouddisk.dao.mapping.UserField;
import com.jmal.clouddisk.dao.util.MyQuery;
import com.jmal.clouddisk.dao.util.MyUpdate;
import com.jmal.clouddisk.dao.util.PageableUtil;
import com.jmal.clouddisk.dao.util.QuerySpecificationUtil;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.model.query.QueryUserDTO;
import com.jmal.clouddisk.model.rbac.ConsumerDO;
import com.jmal.clouddisk.model.rbac.Personalization;
import com.jmal.clouddisk.util.JacksonUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Conditional;
import org.springframework.data.domain.Page;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Slf4j
@Repository
@RequiredArgsConstructor
@Conditional(RelationalDataSourceCondition.class)
public class UserDAOJpaImpl implements IUserDAO, IWriteCommon<ConsumerDO> {

    private final UserRepository userRepository;

    private final DataSourceProperties dataSourceProperties;

    private final IWriteService writeService;

    @Override
    public ConsumerDO save(ConsumerDO consumerDO) {
        CompletableFuture<ConsumerDO> future = writeService.submit(new UserOperation.Create(consumerDO));
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("Error saving ConsumerDO: {}", e.getMessage(), e);
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public void saveAll(Collection<ConsumerDO> consumerDOs) {
        try {
            writeService.submit(new UserOperation.CreateAll(consumerDOs)).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("Error saving ConsumerDOs: {}", e.getMessage(), e);
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public List<ConsumerDO> findAllById(List<String> idList) {
        return userRepository.findAllById(idList);
    }

    @Override
    public void deleteAllById(List<String> idList) {
        CompletableFuture<Void> future = writeService.submit(new UserOperation.DeleteAllById(idList));
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public ConsumerDO findById(String userId) {
        return userRepository.findById(userId).orElse(null);
    }

    @Override
    public void upsert(MyQuery myQuery, MyUpdate myUpdate) {

        Specification<ConsumerDO> spec = QuerySpecificationUtil.toSpecification(myQuery, UserField.allFields());

        Optional<ConsumerDO> optional = userRepository.findOne(spec);

        ConsumerDO entity;

        if (optional.isPresent()) {
            entity = optional.get();
        } else {
            entity = new ConsumerDO();
            applyQueryToEntity(entity, myQuery);
        }
        applyUpdateToEntity(entity, myUpdate);
        CompletableFuture<ConsumerDO> future = writeService.submit(new UserOperation.Create(entity));
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public boolean updateExisting(String userId, String expectedPasswordHash, MyUpdate update) {
        var future = writeService.submit(new UserOperation.UpdateExisting(userId, expectedPasswordHash, update));
        try {
            return future.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CommonException(ExceptionType.SYSTEM_ERROR);
        } catch (Exception e) {
            throw new CommonException(ExceptionType.SYSTEM_ERROR);
        }
    }

    @Override
    public ConsumerDO findByUsername(String username) {
        return userRepository.findByUsername(username).orElse(null);
    }

    @Override
    public ConsumerDO findOneByCreatorTrue() {
        return userRepository.findOneByCreatorTrue().orElse(null);
    }

    @Override
    public long count() {
        return userRepository.count();
    }

    @Override
    public Page<ConsumerDO> findUserList(QueryUserDTO queryDTO) {
        return userRepository.findUserList(queryDTO.getUsername(), queryDTO.getShowName(), PageableUtil.buildPageable(queryDTO));
    }

    @Override
    public ConsumerDO findByShowName(String showName) {
        return userRepository.findByShowName(showName).orElse(null);
    }

    @Override
    public String getUsernameById(String userId) {
        ConsumerDO consumerDO = findById(userId);
        if (consumerDO != null) {
            return consumerDO.getUsername();
        }
        return null;
    }

    @Override
    public List<String> findUsernamesByRoleIdList(Collection<String> roleIdList) {
        if (dataSourceProperties.getType() == DataSourceType.pgsql){
            return userRepository.findUsernamesByRoleIdList_PostgreSQL(roleIdList.toArray(new String[0]));
        } else if (dataSourceProperties.getType() == DataSourceType.mysql) {
            // 格式化为JSON数组的字符串, 例如 "[\"role1\", \"role2\"]"
            String roleIdListAsJson = JacksonUtil.toJSONString(roleIdList);
            return userRepository.findUsernamesByRoleIdList_MySQL(roleIdListAsJson);
        } else if (dataSourceProperties.getType() == DataSourceType.sqlite) {
            return userRepository.findUsernamesByRoleIdList_SQLite(roleIdList);
        }
        return List.of();
    }

    @Override
    public boolean resetAdminPassword(String hash) {
        try {
            return writeService.submit(new UserOperation.ResetAdminPassword(hash)).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public void resetMfaForAllUsers() {
        try {
            writeService.submit(new UserOperation.ResetMfaForAllUsers()).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public List<String> findUsernamesByGroupIdList(Collection<String> groupIdList) {
        if (dataSourceProperties.getType() == DataSourceType.pgsql){
            return userRepository.findUsernamesByGroupIdList_PostgreSQL(groupIdList.toArray(new String[0]));
        } else if (dataSourceProperties.getType() == DataSourceType.mysql) {
            // 格式化为JSON数组的字符串, 例如 "[\"role1\", \"role2\"]"
            String roleIdListAsJson = JacksonUtil.toJSONString(groupIdList);
            return userRepository.findUsernamesByGroupIdList_MySQL(roleIdListAsJson);
        } else if (dataSourceProperties.getType() == DataSourceType.sqlite) {
            return userRepository.findUsernamesByGroupIdList_SQLite(groupIdList);
        }
        return List.of();
    }

    @Override
    public List<ConsumerDO> findAllByUsername(List<String> toRemoveUsernameList) {
        return userRepository.findAllByUsernameIn(toRemoveUsernameList);
    }

    public void applyUpdateToEntity(ConsumerDO entity, MyUpdate update) {
        // 处理 set 操作
        for (var entry : update.getOperations().entrySet()) {
            setConsumerField(entity, entry.getKey(), entry.getValue());
        }
    }

    public void applyQueryToEntity(ConsumerDO entity, MyQuery query) {
        for (var entry : query.getEqMap().entrySet()) {
            setConsumerField(entity, entry.getKey(), entry.getValue());
        }
    }

    private static void setConsumerField(ConsumerDO entity, String logicalFieldName, Object value) {
        try {
            // 检查是否为 unset 操作
            boolean isUnset = (value == MyUpdate.UNSET);
            switch (logicalFieldName) {
                case "id" -> entity.setId(Convert.toStr(value));
                case "mfaEnabled" -> entity.setMfaEnabled(isUnset ? null : Convert.toBool(value));
                case "quota" -> entity.setQuota(isUnset ? null : Convert.toInt(value));
                case "webpDisabled" -> entity.setWebpDisabled(isUnset ? null : Convert.toBool(value));
                case "createdTime" -> entity.setCreatedTime(isUnset ? null : Convert.convertQuietly(Instant.class, value, Instant.now()));
                case "takeUpSpace" -> entity.setTakeUpSpace(isUnset ? null : Convert.toLong(value));
                case "updatedTime" -> entity.setUpdatedTime(isUnset ? null : Convert.convertQuietly(Instant.class, value, Instant.now()));
                case "avatar" -> entity.setAvatar(isUnset ? null : Convert.toStr(value));
                case "introduction" -> entity.setIntroduction(isUnset ? null : Convert.toStr(value));
                case "mfaSecret" -> entity.setMfaSecret(isUnset ? null : Convert.toStr(value));
                case "password" -> entity.setPassword(isUnset ? null : Convert.toStr(value));
                case "showName" -> entity.setShowName(isUnset ? null : Convert.toStr(value));
                case "slogan" -> entity.setSlogan(isUnset ? null : Convert.toStr(value));
                case "username" -> entity.setUsername(isUnset ? null : Convert.toStr(value));
                case "roles" -> entity.setRoles(isUnset ? null : Convert.toList(String.class, value));
                case "groups" -> entity.setGroups(isUnset ? null : Convert.toList(String.class, value));
                case "personalization" -> entity.setPersonalization(isUnset ? null : value == null ? null : (Personalization) value);
                default -> log.warn("Unknown field: {} with value: {}", logicalFieldName, value);
            }
        } catch (Exception e) {
            log.error("Error setting field {} with value {}: {}", logicalFieldName, value, e.getMessage());
        }
    }

    @Override
    public void AsyncSaveAll(Iterable<ConsumerDO> entities) {
        writeService.submit(new UserOperation.CreateAll(entities));
    }
}
