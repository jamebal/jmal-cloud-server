package com.jmal.clouddisk.service.impl;

import cn.hutool.core.text.CharSequenceUtil;
import cn.hutool.core.util.RandomUtil;
import com.jmal.clouddisk.dao.IFileDAO;
import com.jmal.clouddisk.dao.ITagDAO;
import com.jmal.clouddisk.exception.CommonException;
import com.jmal.clouddisk.exception.ExceptionType;
import com.jmal.clouddisk.service.ShareAccess;
import com.jmal.clouddisk.lucene.LuceneQueryService;
import com.jmal.clouddisk.model.Tag;
import com.jmal.clouddisk.model.TagDO;
import com.jmal.clouddisk.model.TagDTO;
import com.jmal.clouddisk.util.ResponseResult;
import com.jmal.clouddisk.util.ResultUtil;
import lombok.RequiredArgsConstructor;
import org.bson.types.ObjectId;
import org.springframework.beans.BeanUtils;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * @author jmal
 * @Description 分类管理
 * @Date 2020/10/26 5:51 下午
 */
@Service
@RequiredArgsConstructor
public class TagService {

    private final ITagDAO tagDAO;

    private final IFileDAO fileDAO;

    private final LuceneQueryService luceneQueryService;

    private final UserLoginHolder userLoginHolder;

    /**
     * 标签列表
     * @param userId userId
     * @return List<TagDTO>
     */
    public List<TagDTO> list(String userId) {
        List<TagDO> tagList = tagDAO.findTags(userId);
        return tagList.stream()
                .map(tag -> {
                    TagDTO tagDTO = new TagDTO();
                    BeanUtils.copyProperties(tag, tagDTO);
                    return tagDTO;
                })
                .sorted()
                .collect(Collectors.toList());
    }

    public List<TagDTO> listFileTags() {
        String userId = userLoginHolder.getUserId();
        ShareAccess.requireOwner(userId, userId);
        return list(userId);
    }

    public TagDO requireFileTag(String userId, String id) {
        TagDO tag = CharSequenceUtil.isBlank(id) ? null : getTagInfo(id);
        ShareAccess.requireOwner(userId, tag == null ? null : tag.getUserId());
        return tag;
    }

    public TagDO requireSiteTag(String id) {
        TagDO tag = getTagInfo(id);
        if (tag == null || CharSequenceUtil.isNotBlank(tag.getUserId())) {
            throw new CommonException(ExceptionType.PERMISSION_DENIED);
        }
        return tag;
    }

    /**
     * 带有文章数的标签列表
     * @return List<TagDTO>
     */
    public List<TagDTO> listTagsOfArticle() {
        List<TagDO> tagList = tagDAO.findTags(null);
        return tagList.stream().map(tag -> {
            TagDTO tagDTO = new TagDTO();
            BeanUtils.copyProperties(tag, tagDTO);
            getTagArticlesNum(tagDTO);
            tagDTO.setFontSize(Math.round(Math.log(tagDTO.getArticleNum() * 5d) * 10d));
            tagDTO.setColor("rgb(" + Math.round(Math.random() * 100 + 80) + "," + Math.round(Math.random() * 100 + 80) + "," + Math.round(Math.random() * 100 + 80) + ")");
            return tagDTO;
        }).filter(tag -> tag.getArticleNum() > 0).sorted().toList();
    }

    /**
     * 获取标签的文章数
     * @param tagDTO tagDTO
     */
    private void getTagArticlesNum(TagDTO tagDTO) {
        tagDTO.setArticleNum(luceneQueryService.countByTagId(tagDTO.getId()));
    }

    /***
     * 获取标签信息
     * @param userId 用户id
     * @param tagName 标签名
     * @return 一个分类信息
     */
    public TagDO getTagInfo(String userId, String tagName) {
        return tagDAO.findOneTagByUserIdAndName(userId, tagName);
    }

    /***
     * 获取标签信息
     * @param tagSlugName 标签缩略名
     * @return 一个分类信息
     */
    public TagDO getTagInfoBySlug(String tagSlugName) {
        TagDO tag = tagDAO.findOneTagByUserIdIsNullAndSlugName(tagSlugName);
        if (tag == null) {
            tag = getTagInfo(null, tagSlugName);
        }
        return tag;
    }

    /***
     * 标签信息
     * @param tagId tagId
     * @return Tag
     */
    public TagDO getTagInfo(String tagId) {
        return tagDAO.findById(tagId);
    }

    /***
     * 添加标签
     * @param tagDTO TagDTO
     * @return ResponseResult
     */
    public ResponseResult<Object> add(TagDTO tagDTO) {
        if (tagExists(tagDTO)) {
            return ResultUtil.warning("该标签名称已存在");
        }
        tagDTO.setSlug(getSlug(tagDTO));
        TagDO tag = new TagDO();
        BeanUtils.copyProperties(tagDTO, tag);
        tag.setId(null);
        tagDAO.save(tag);
        return ResultUtil.success();
    }

    private boolean tagExists(TagDTO tagDTO) {
        TagDO tag = getTagInfo(null, tagDTO.getName());
        return tag != null;
    }

    /***
     * 更新标签
     * @param tagDTO TagDTO
     * @return ResponseResult
     */
    public ResponseResult<Object> update(TagDTO tagDTO) {
        TagDO tag1 = getTagInfo(tagDTO.getId());
        if (tag1 == null) {
            return ResultUtil.warning("该标签不存在");
        }
        if (CharSequenceUtil.isBlank(tag1.getUserId())) {
            if (tagDAO.existsByNameAndIdNot(tagDTO.getName(), tagDTO.getId())) {
                return ResultUtil.warning("该标签名称已存在");
            }
            tagDTO.setSlug(getSlug(tagDTO));
        } else {
            TagDO sameName = getTagInfo(tag1.getUserId(), tagDTO.getName());
            if (sameName != null && !tag1.getId().equals(sameName.getId())) {
                return ResultUtil.warning("该标签名称已存在");
            }
            tagDTO.setSlug(tagDTO.getName());
        }
        tagDTO.setUserId(tag1.getUserId());
        TagDO tag = new TagDO();
        BeanUtils.copyProperties(tagDTO, tag);
        tagDAO.save(tag);
        return ResultUtil.success();
    }

    private String getSlug(TagDTO tagDTO) {
        String baseSlug = CharSequenceUtil.isBlank(tagDTO.getSlug()) ? tagDTO.getName() : tagDTO.getSlug();
        String id = tagDTO.getId();

        if (!tagDAO.existsBySlugAndIdNot(baseSlug, id)) {
            return baseSlug;
        }

        for (int i = 0; i < 20; i++) {
            String trySlug = baseSlug + RandomUtil.randomInt(1, 10000);
            if (!tagDAO.existsBySlugAndIdNot(trySlug, id)) {
                return trySlug;
            }
        }
        return new ObjectId().toHexString();
    }

    /***
     * 删除标签
     * @param tagIdList tagIdList
     */
    public void delete(List<String> tagIdList) {
        tagDAO.removeByIdIn(tagIdList);
    }

    /**
     * 根据标签名获取标签Id
     * 没有相应的标签名则添加
     *
     * @param tagNames 签名集合
     * @return 标签Id集合
     */
    public String[] getTagIdsByNames(String[] tagNames) {
        if (tagNames == null) {
            return new String[]{};
        }
        List<String> tagNameList = Arrays.asList(tagNames);
        return tagNameList.parallelStream().map(tagName -> getTagIdByName(tagName, null, null).getTagId()).toArray(String[]::new);
    }

    /**
     * 根据标签DTO列表获取标签Id
     *
     * @param tagDTOList 标签DTO列表
     * @param userId     用户id
     * @return 标签Id集合
     */
    public List<Tag> getTagIdsByTagDTOList(List<TagDTO> tagDTOList, String userId) {
        if (tagDTOList == null) {
            return new ArrayList<>();
        }
        return tagDTOList.stream().map(tagDTO -> {
            if (CharSequenceUtil.isBlank(tagDTO.getId())) {
                return getTagIdByName(tagDTO.getName(), tagDTO.getColor(), userId);
            }
            TagDO tag = requireFileTag(userId, tagDTO.getId());
            String color = tagDTO.getColor();
            if (CharSequenceUtil.isNotBlank(color) && !color.equals(tag.getColor())) {
                updateFileDocumentTag(color, tag.getName(), tag);
                tag.setColor(color);
                tagDAO.save(tag);
            }
            return toFileTag(tag);
        }).toList();
    }

    private Tag getTagIdByName(String tagName, String color, String userId) {
        TagDO tag = getTagInfo(userId, tagName);
        if (tag == null) {
            // 添加新标签
            tag = new TagDO();
            tag.setId(new ObjectId().toHexString());
        } else {
            boolean tagChange = CharSequenceUtil.isNotBlank(color) && !color.equals(tag.getColor());
            if (CharSequenceUtil.isNotBlank(tagName) && !tagName.equals(tag.getName())) {
                tagChange = true;
            }
            if (tagChange) {
                // 更改了标签, 则需修改fileDocument中tags
                updateFileDocumentTag(color, tagName, tag);
            }
        }
        if (CharSequenceUtil.isNotBlank(userId)) {
            tag.setUserId(userId);
        }
        if (CharSequenceUtil.isNotBlank(color)) {
            tag.setColor(color);
        }
        tag.setName(tagName);
        tag.setSlug(tagName);
        tagDAO.save(tag);
        return toFileTag(tag);
    }

    private static Tag toFileTag(TagDO tag) {
        Tag fileTag = new Tag();
        fileTag.setTagId(tag.getId());
        fileTag.setName(tag.getName());
        fileTag.setColor(tag.getColor());
        return fileTag;
    }

    /**
     * 更新fileDocument中tags
     * @param color 新的颜色
     * @param tagName 新的标签名
     * @param tag 标签
     */
    private void updateFileDocumentTag(String color, String tagName, TagDO tag) {
        fileDAO.updateTagInfoInFiles(tag.getId(), tagName, color);
    }

    /***
     * 根据id查询标签列表
     * @param tagIds 标签id集合
     * @return 标签列表
     */
    public List<TagDO> getTagListByIds(List<String> tagIds) {
        return tagDAO.findAllById(tagIds);
    }

    /**
     * 更新标签排序
     * @param tagIdList 标签Id列表
     */
    public void updateTagSort(List<String> tagIdList) {
        if (tagIdList == null || tagIdList.isEmpty()) {
            return;
        }
        String userId = userLoginHolder.getUserId();
        tagIdList.forEach(id -> requireFileTag(userId, id));
        List<TagDTO> tagDTOList = new ArrayList<>();
        for (int i = 0; i < tagIdList.size(); i++) {
            TagDTO tagDTO = new TagDTO();
            tagDTO.setSort(i);
            tagDTO.setId(tagIdList.get(i));
            tagDTOList.add(tagDTO);
        }
        tagDTOList.parallelStream().forEach(tagDTO -> tagDAO.updateSortById(tagDTO.getId(), tagDTO.getSort()));
    }
}
