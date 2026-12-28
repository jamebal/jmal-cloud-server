package com.jmal.clouddisk.dao.impl.jpa;

import com.jmal.clouddisk.config.jpa.RelationalDataSourceCondition;
import com.jmal.clouddisk.dao.ITrashDAO;
import com.jmal.clouddisk.dao.impl.jpa.repository.FileMetadataRepository;
import com.jmal.clouddisk.dao.impl.jpa.repository.TrashRepository;
import com.jmal.clouddisk.dao.impl.jpa.write.IWriteService;
import com.jmal.clouddisk.dao.impl.jpa.write.trash.TrashOperation;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.model.Trash;
import com.jmal.clouddisk.model.file.FileDocument;
import com.jmal.clouddisk.model.file.TrashEntityDO;
import com.jmal.clouddisk.model.file.dto.FileBaseDTO;
import com.jmal.clouddisk.service.impl.CommonFileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@Slf4j
@Repository
@RequiredArgsConstructor
@Conditional(RelationalDataSourceCondition.class)
public class TrashDAOJpaImpl implements ITrashDAO {

    private final TrashRepository trashRepository;

    private final FileMetadataRepository fileMetadataRepository;

    private final IWriteService writeService;


    @Override
    public long getOccupiedSpace(String userId, String collectionName) {
        if (CommonFileService.COLLECTION_NAME.equals(collectionName)) {
            Long space = fileMetadataRepository.calculateTotalSizeByUserId(userId);
            return space != null ? space : 0L;
        } else if (CommonFileService.TRASH_COLLECTION_NAME.equals(collectionName)) {
            Long space = trashRepository.calculateTotalSizeByUserId(userId);
            return space != null ? space : 0L;
        }
        return 0L;
    }

    @Override
    public void saveAll(List<Trash> trashList) {
        try {
            writeService.submit(new TrashOperation.CreateAll(trashList)).get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

    @Override
    public List<String> findIdsByUserIdAndIdIn(String userId, List<String> fileIds) {
        return trashRepository.findIdsByUserIdAndPublicIdIn(userId, fileIds);
    }

    @Override
    public FileDocument findAndRemoveByUserIdAndId(String userId, String trashFileId) {
        TrashEntityDO trashEntityDO = trashRepository.findByUserIdAndPublicId(userId, trashFileId).orElse(null);
        if (trashEntityDO != null) {
            try {
                writeService.submit(new TrashOperation.DeleteById(trashFileId)).get(10, TimeUnit.SECONDS);
                return trashEntityDO.toFileDocument();
            } catch (Exception e) {
                throw new CommonException(e.getMessage());
            }
        }
        return null;
    }

    @Override
    public List<String> findAllIdsAndRemove(String userId) {
        List<String> ids = trashRepository.findAllIdsByUserId(userId);
        if (!ids.isEmpty()) {
            try {
                writeService.submit(new TrashOperation.DeleteAll(ids)).get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new CommonException(e.getMessage());
            }
        }
        return ids;
    }

    @Override
    public List<FileBaseDTO> findAllFileBaseDTOAndRemoveByUserIdAndIdIn(String userId, List<String> fileIds) {
        List<FileBaseDTO> filesToDelete = trashRepository.findAllTrashFileBaseDTOByUserIdAndIdIn(userId, fileIds);
        if (filesToDelete.isEmpty()) {
            return List.of();
        }
        List<String> foundIds = filesToDelete.stream().map(FileBaseDTO::getId).toList();
        removeAllByIdIn(foundIds);
        return filesToDelete;
    }

    private void removeAllByIdIn(List<String> foundIds) {
        CompletableFuture<Void> future = writeService.submit(new TrashOperation.DeleteAllByIdInBatch(foundIds));
        try {
            future.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new CommonException(e.getMessage());
        }
    }

}
