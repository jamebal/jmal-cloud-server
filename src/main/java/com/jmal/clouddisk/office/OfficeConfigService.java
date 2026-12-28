package com.jmal.clouddisk.office;

import cn.hutool.core.util.StrUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.signers.JWTSigner;
import cn.hutool.jwt.signers.JWTSignerUtil;
import com.jmal.clouddisk.dao.IOfficeConfigDAO;
import com.jmal.clouddisk.office.model.OfficeConfigDO;
import com.jmal.clouddisk.office.model.OfficeConfigDTO;
import com.jmal.clouddisk.service.Constants;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class OfficeConfigService {

    private final IOfficeConfigDAO officeConfigDAO;

    private final TextEncryptor textEncryptor;

    private volatile OfficeConfigDTO officeConfigDTO;

    OfficeConfigDTO getOfficeConfigCache() {
        if (officeConfigDTO == null) {
            synchronized (this) {
                if (officeConfigDTO == null) {
                    OfficeConfigDO officeConfigDO = officeConfigDAO.findOne();
                    if (officeConfigDO == null) {
                        officeConfigDTO = new OfficeConfigDTO();
                    } else {
                        officeConfigDTO = officeConfigDO.toOfficeConfigCache(textEncryptor);
                    }
                }
            }
        }
        return officeConfigDTO;
    }

    static String createOfficeToken(final Map<String, Object> payloadClaims, String secret) {
        if (StrUtil.isBlank(secret)) {
            return "";
        }
        final JWTSigner signer = JWTSignerUtil.hs256(secret.getBytes(StandardCharsets.UTF_8));
        JWT jwt = JWT.create().addPayloads(payloadClaims);
        return jwt.sign(signer);
    }

    public OfficeConfigDTO getOfficeConfig() {
        OfficeConfigDTO officeConfigDTO = getOfficeConfigCache();
        OfficeConfigDTO officeConfigVO = new OfficeConfigDTO();
        officeConfigVO.setDocumentServer(officeConfigDTO.getDocumentServer());
        officeConfigVO.setCallbackServer(officeConfigDTO.getCallbackServer());
        officeConfigVO.setTokenEnabled(officeConfigDTO.isTokenEnabled());
        officeConfigVO.setFormat(officeConfigDTO.getFormat());
        if (StrUtil.isNotBlank(officeConfigDTO.getSecret())) {
            officeConfigVO.setSecret(Constants.VO_KEY);
        }
        return officeConfigVO;
    }

    public synchronized void setOfficeConfig(OfficeConfigDTO updated) {
        String secret = Constants.VO_KEY.equals(updated.getSecret())
                ? getOfficeConfigCache().getSecret() : updated.getSecret();
        OfficeConfigDTO snapshot = new OfficeConfigDTO();
        snapshot.setDocumentServer(updated.getDocumentServer());
        snapshot.setCallbackServer(updated.getCallbackServer());
        snapshot.setFormat(updated.getFormat());
        snapshot.setTokenEnabled(StrUtil.isNotBlank(secret));
        snapshot.setSecret(secret);
        officeConfigDAO.upsert(snapshot.toOfficeConfigDO(textEncryptor));
        officeConfigDTO = snapshot;
    }
}
