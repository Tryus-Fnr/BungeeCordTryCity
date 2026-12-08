package net.md_5.bungee.util;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

public class ConcurrentCaseInsensitiveMapTest
{

    private static final int THREADS = 8;

    @Test
    public void testCaseInsensitive()
    {
        Map<String, Integer> map = new ConcurrentCaseInsensitiveMap<>( Map.of( "SMP-Lobby-1", 1 ) );

        assertEquals( 1, map.get( "smp-lobby-1" ) );
        assertEquals( "SMP-Lobby-1", map.keySet().iterator().next() );
        assertEquals( 1, map.remove( "smp-LOBBY-1" ) );
        assertTrue( map.isEmpty() );
    }

    @Test
    public void testNullLookup()
    {
        Map<String, Integer> map = new ConcurrentCaseInsensitiveMap<>();

        assertNull( map.get( null ) );
        assertNull( map.remove( null ) );
        assertFalse( map.containsKey( null ) );
        assertEquals( 5, map.getOrDefault( null, 5 ) );
    }

    @Test
    public void testConcurrentRegistration() throws Exception
    {
        Map<String, Integer> map = new ConcurrentCaseInsensitiveMap<>();
        ExecutorService executor = Executors.newFixedThreadPool( THREADS );
        try
        {
            for ( int round = 0; round < 200; round++ )
            {
                CountDownLatch start = new CountDownLatch( 1 );
                List<Future<?>> futures = new ArrayList<>();
                for ( int t = 0; t < THREADS; t++ )
                {
                    int thread = t;
                    futures.add( executor.submit( () ->
                    {
                        start.await();
                        for ( int i = 0; i < 50; i++ )
                        {
                            map.put( "Server-" + thread + "-" + i, i );
                            map.values().forEach( value -> assertNotNull( value ) );
                        }
                        for ( int i = 1; i < 50; i++ )
                        {
                            map.remove( "server-" + thread + "-" + i );
                        }
                        return null;
                    } ) );
                }
                start.countDown();
                for ( Future<?> future : futures )
                {
                    future.get();
                }

                int seen = 0;
                for ( Integer ignored : map.values() )
                {
                    seen++;
                }
                assertEquals( THREADS, seen );
                assertEquals( THREADS, map.size() );
            }
        } finally
        {
            executor.shutdownNow();
        }
    }
}
