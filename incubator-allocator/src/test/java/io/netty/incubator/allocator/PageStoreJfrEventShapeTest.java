/*
 * Copyright 2026 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package io.netty.incubator.allocator;

import jdk.jfr.Event;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** A JFR event field typed as another event class can deadlock on the metadata lock. */
@EnabledForJreRange(min = JRE.JAVA_11)
class PageStoreJfrEventShapeTest {
    private static final Class<?>[] EVENTS = {
            PageStoreMapEvent.class, PageStoreUnmapEvent.class, PageStorePurgeEvent.class, PageStoreReclaimEvent.class,
            AllocateChunkEvent.class, FreeChunkEvent.class, AllocateBufferEvent.class,
            ReallocateBufferEvent.class, FreeBufferEvent.class, PageStoreStateEvent.class};

    @Test
    void noEventClassOfTheModuleHasAFieldOfAnotherEventType() {
        for (Class<?> event : EVENTS) {
            List<String> found = new ArrayList<String>();
            for (Class<?> c = event; c != Event.class && c != null; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    Class<?> fieldType = field.getType();
                    while (fieldType.isArray()) {
                        fieldType = fieldType.getComponentType();
                    }
                    if (Event.class.isAssignableFrom(fieldType) && fieldType != c) {
                        found.add(c.getName() + "." + field.getName() + " : " + field.getType().getName());
                    }
                }
            }
            assertEquals(Collections.emptyList(), found, event.getName());
        }
    }
}
