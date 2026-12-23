/*
 * Copyright (c) 2026. Vladimir Ivanov
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.a_cappella.presto.ps;

import io.aeron.Publication;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

public class PublicationHelperTest {
    private final PublicationHelper _helper = new PublicationHelper();
    private final UnsafeBuffer _buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(64));
    private final Publication _ipc = mock(Publication.class);
    private final Publication _net = mock(Publication.class);

    private int offer(Publication ipc, boolean ipcConnected, boolean netConnected) {
        when(_ipc.isConnected()).thenReturn(ipcConnected);
        when(_net.isConnected()).thenReturn(netConnected);
        when(_ipc.offer(_buffer, 0, 64)).thenReturn(ipcConnected ? 64L : Publication.NOT_CONNECTED);
        when(_net.offer(_buffer, 0, 64)).thenReturn(netConnected ? 64L : Publication.NOT_CONNECTED);
        return _helper.offer(ipc, _net, _buffer, 0, 64);
    }

    @Test
    public void localAndRemoteSubscribersGetBoth() {
        assertTrue(PublicationHelper.isPublished(offer(_ipc, true, true)));

        verify(_ipc).offer(_buffer, 0, 64);
        verify(_net).offer(_buffer, 0, 64);
    }

    @Test
    public void onlyLocalSubscribers() {
        assertTrue(PublicationHelper.isPublished(offer(_ipc, true, false)));

        verify(_ipc).offer(_buffer, 0, 64);
        verify(_net, never()).offer(_buffer, 0, 64);
    }

    @Test
    public void onlyRemoteSubscribers() {
        assertTrue(PublicationHelper.isPublished(offer(_ipc, false, true)));

        verify(_ipc, never()).offer(_buffer, 0, 64);
        verify(_net).offer(_buffer, 0, 64);
    }

    @Test
    public void noSubscribersIsReportedAsNotPublished() {
        assertFalse(PublicationHelper.isPublished(offer(_ipc, false, false)));

        verify(_ipc).offer(_buffer, 0, 64);
        verify(_net, never()).offer(_buffer, 0, 64);
    }

    @Test
    public void withoutIpcLoopbackOnlyTheNetworkIsUsed() {
        assertTrue(PublicationHelper.isPublished(offer(null, false, true)));

        verify(_net).offer(_buffer, 0, 64);
        verify(_ipc, never()).offer(_buffer, 0, 64);
    }
}
