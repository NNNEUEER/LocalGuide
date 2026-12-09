package com.travelmind.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.travelmind.dto.Result;
import com.travelmind.dto.UserDTO;
import com.travelmind.entity.Follow;
import com.travelmind.mapper.FollowMapper;
import com.travelmind.service.IFollowService;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.travelmind.service.IUserService;
import com.travelmind.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import jakarta.annotation.Resource;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private IUserService userService;

    @Override
    public Result isFollow(Long followUserId) {
        Long userId = UserHolder.getUser().getId();
        long count = query().eq("user_id", userId).
                eq("follow_user_id", followUserId).count();
        return Result.ok(count>0);
    }

    @Override
    public Result follow(Long followUserId, Boolean isFollow) {
        Long userId = UserHolder.getUser().getId();
        String key = "follows:"+ userId;
        //关注了吗
        if(isFollow){
            Follow follow = new Follow();
            follow.setUserId(userId);
            follow.setFollowUserId(followUserId);
            boolean isSuccess = save(follow);
            if(isSuccess){
                // 存进Redis
                stringRedisTemplate.opsForSet().add(key,followUserId.toString());
            }
        }else{
            boolean isSuccess = remove(new QueryWrapper<Follow>().
                    eq("user_id", userId).
                    eq("follow_user_id", followUserId));
            if(isSuccess){
                stringRedisTemplate.opsForZSet().remove(key,followUserId.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result followCommons(Long id) {
        Long userId = UserHolder.getUser().getId();
        String key = "follows:" + userId;
        String key1 = "follows:" +id;
        Set<String> intersect = stringRedisTemplate.opsForSet().intersect(key, key1);
        List<Long> ids = intersect.stream().map(Long::valueOf).collect(Collectors.toList());
        if(ids.isEmpty()){
            return Result.ok();
        }
        List<UserDTO> users = userService.listByIds(ids)
                .stream()
                .map(user ->BeanUtil.copyProperties(user,UserDTO.class))
                .collect(Collectors.toList());;
        return Result.ok(users);
    }
}
