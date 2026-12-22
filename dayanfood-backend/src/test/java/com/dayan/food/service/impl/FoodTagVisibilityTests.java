package com.dayan.food.service.impl;

import com.dayan.food.entity.enums.UserRole;
import com.dayan.food.entity.vo.FoodTagVO;
import com.dayan.food.mapper.AppUserMapper;
import com.dayan.food.mapper.FoodTagMapper;
import com.dayan.food.support.TestActors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FoodTagVisibilityTests {
    final FoodTagMapper tags = mock(FoodTagMapper.class);
    final AppUserMapper users = mock(AppUserMapper.class);
    final FoodTagServiceImpl service = new FoodTagServiceImpl(tags, users);

    @AfterEach
    void cleanup() {
        TestActors.clear();
    }

    @Test
    void anonymousCannotDiscoverPendingFoodRelations() {
        when(tags.canAccessFood(4L, null, false)).thenReturn(0);
        assertEquals(404, assertThrows(ResponseStatusException.class, () -> service.forFood(4L, null)).getStatusCode().value());
        verify(tags, never()).findForFood(4L, null, false);
    }

    @Test
    void oldIdsFollowEntireCanonicalChainInBatch() {
        when(tags.findByIds(List.of(1L, 2L, 3L))).thenReturn(List.of(
                tag(1L, "MERGED", 2L),
                tag(2L, "MERGED", 3L),
                tag(3L, "APPROVED", null)
        ));
        assertEquals(List.of(3L), service.canonicalIds(List.of(1L, 2L, 3L)));
        verify(tags, times(1)).findByIds(List.of(1L, 2L, 3L));
        verify(tags, never()).findById(any());
    }

    @Test
    void corruptCycleIsRejected() {
        when(tags.findByIds(List.of(1L))).thenReturn(List.of(tag(1L, "MERGED", 2L)));
        when(tags.findByIds(List.of(2L))).thenReturn(List.of(tag(2L, "MERGED", 1L)));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> service.canonicalIds(List.of(1L))).getStatusCode().value());
    }

    @Test
    void emptyTagListSkipsGovernanceLockAndInserts() {
        TestActors.bind(users, "owner", 1L, UserRole.USER);
        service.replaceFoodTags(9L, List.of(), "owner");
        verify(tags).deleteLinks(9L);
        verify(tags, never()).lockGovernance();
        verify(tags, never()).insertLinks(anyLong(), anyList());
    }

    @Test
    void nullOnlyTagListSkipsGovernanceLockAndInserts() {
        TestActors.bind(users, "owner", 1L, UserRole.USER);
        service.replaceFoodTags(9L, java.util.Collections.singletonList(null), "owner");
        verify(tags).deleteLinks(9L);
        verify(tags, never()).lockGovernance();
        verify(tags, never()).insertLinks(anyLong(), anyList());
    }

    FoodTagVO tag(long id, String status, Long target) {
        return new FoodTagVO(id, "TASTE", "t" + id, status, target, 0, 1L, null, null);
    }
}
