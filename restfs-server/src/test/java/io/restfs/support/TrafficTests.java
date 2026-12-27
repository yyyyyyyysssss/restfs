package io.restfs.support;

import io.restfs.api.ApiException;
import io.restfs.api.ErrorCode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TrafficTests {
    @Test void uploadHintsCombineOnlyApplicableCeilings() {
        var policies = mock(ResourcePolicies.class);
        when(policies.uploadHint(any(),anyString())).thenCallRealMethod();
        when(policies.get(anyString())).thenReturn(ResourcePolicies.EMPTY);
        assertEquals(new ResourcePolicies.UploadHint(0,0), policies.uploadHint("app","LOCAL"));
        when(policies.get("node")).thenReturn(limit(4));
        when(policies.get("app:app")).thenReturn(new ResourcePolicies.Policy(
                100,0,0,0,0,0,0,0,0,null,null,false,false,false,false));
        when(policies.get("storage:LOCAL")).thenReturn(new ResourcePolicies.Policy(
                200,0,2,0,0,0,0,0,0,null,null,false,false,false,false));
        assertEquals(new ResourcePolicies.UploadHint(102400,2), policies.uploadHint("app","LOCAL"));
        assertEquals(new ResourcePolicies.UploadHint(204800,2), policies.uploadHint(null,"LOCAL"));
        assertEquals(new ResourcePolicies.UploadHint(102400,4), policies.uploadHint("app","other"));
    }

    @Test void rejectedAcquisitionReleasesEarlierScopesAndKeepsDirectionsIndependent() {
        var policies = mock(ResourcePolicies.class);
        when(policies.get(anyString())).thenReturn(ResourcePolicies.EMPTY);
        when(policies.get("node")).thenReturn(limit(2));
        when(policies.get("storage:LOCAL")).thenReturn(limit(1));
        var traffic = new Traffic(policies,".","","");
        var first = traffic.new Budget();
        first.begin("one","LOCAL",false,0);
        var rejected = traffic.new Budget();
        var failure = assertThrows(ApiException.class, () -> rejected.begin("two","LOCAL",false,0));
        assertEquals(ErrorCode.RATE_LIMITED,failure.getCode());
        rejected.close();

        var other = traffic.new Budget();
        other.begin("two","remote",false,0);
        var upload = traffic.new Budget();
        upload.begin("two","LOCAL",true,0);
        var excess = traffic.new Budget();
        assertThrows(ApiException.class, () -> excess.begin("three","remote",false,0));
        excess.close();
        first.close();
        var resumed = traffic.new Budget();
        resumed.begin("two","LOCAL",false,0);
        resumed.close();
        upload.close();
        other.close();
    }

    @Test void lateWakeupsDoNotAccumulateIntoBandwidthLoss() {
        var lane = new Traffic.Lane();
        assertEquals(2_000_000L,lane.reserve(0,8192,4000));
        assertEquals(4_000_000L,lane.reserve(16_000_000L,8192,4000));
        assertEquals(102_000_000L,lane.reserve(100_000_000L,8192,4000));
    }

    @Test void sharedBandwidthQueuesSimultaneousChunksAndDoesNotAccumulateIdleCredit() {
        var lane = new Traffic.Lane();
        assertEquals(500_000_000L,lane.reserve(0,512,1));
        assertEquals(1_000_000_000L,lane.reserve(0,512,1));
        assertEquals(3_000_000_000L,lane.reserve(2_000_000_000L,1024,1));
    }

    private ResourcePolicies.Policy limit(int count) {
        return new ResourcePolicies.Policy(0,0,count,count,0,0,0,0,0,null,null,false,false,false,false);
    }
}
