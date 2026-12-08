package net.md_5.bungee.util;

import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Thread safe counterpart of {@link CaseInsensitiveMap}. Keys keep their case,
 * iteration never fails while other threads add or remove entries.
 *
 * @param <V> the type of the values
 */
public class ConcurrentCaseInsensitiveMap<V> extends ConcurrentSkipListMap<String, V>
{

    public ConcurrentCaseInsensitiveMap()
    {
        super( String.CASE_INSENSITIVE_ORDER );
    }

    public ConcurrentCaseInsensitiveMap(Map<? extends String, ? extends V> map)
    {
        this();
        putAll( map );
    }

    // CaseInsensitiveMap allows looking up null, the skip list would throw

    @Override
    public V get(Object key)
    {
        return ( key == null ) ? null : super.get( key );
    }

    @Override
    public V getOrDefault(Object key, V defaultValue)
    {
        return ( key == null ) ? defaultValue : super.getOrDefault( key, defaultValue );
    }

    @Override
    public boolean containsKey(Object key)
    {
        return key != null && super.containsKey( key );
    }

    @Override
    public V remove(Object key)
    {
        return ( key == null ) ? null : super.remove( key );
    }
}
