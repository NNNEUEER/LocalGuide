package com.travelmind.service;

import com.travelmind.dto.Result;
import com.travelmind.entity.Follow;
import com.baomidou.mybatisplus.spring.service.IService;

public interface IFollowService extends IService<Follow> {

    Result isFollow(Long followUserId);

    Result follow(Long followUserId, Boolean isFollow);

    Result followCommons(Long id);
}
