package com.implmind.server.document.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.implmind.server.document.entity.IngestTask;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface IngestTaskMapper extends BaseMapper<IngestTask> {}
