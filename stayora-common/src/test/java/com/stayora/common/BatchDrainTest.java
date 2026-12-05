package com.stayora.common;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class BatchDrainTest {
    @Test public void drainsFiveHundredItemsAcrossPages() {
        List<Integer> queue=new ArrayList<>();for(int i=0;i<500;i++)queue.add(i);
        Set<Integer> visited=new HashSet<>();
        int count=BatchDrain.run(5000,()->new ArrayList<>(queue.subList(0,Math.min(100,queue.size()))),item->{assertTrue(visited.add(item));queue.remove(item);});
        assertEquals(500,count);assertTrue(queue.isEmpty());
    }
    @Test public void deferredFailuresDoNotStarveFollowingPages() {
        List<Integer> queue=new ArrayList<>(),retry=new ArrayList<>();for(int i=0;i<500;i++)queue.add(i);
        int count=BatchDrain.run(5000,()->new ArrayList<>(queue.subList(0,Math.min(30,queue.size()))),item->{queue.remove(item);if(item%7==0)retry.add(item);});
        assertEquals(500,count);assertEquals(72,retry.size());assertTrue(queue.isEmpty());
    }
    @Test public void zeroBudgetDoesNotRunAndBadQueueHasHardBound() {
        assertEquals(0,BatchDrain.run(0,()->{fail();return Collections.emptyList();},item->fail()));
        assertEquals(100,BatchDrain.run(5000,()->Collections.singletonList(1),item->{}));
    }
}
