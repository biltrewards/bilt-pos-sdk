package com.bilt.pos.session.internal;

import static org.junit.jupiter.api.Assertions.*;

import com.bilt.pos.nexo.model.MessageCategoryType;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NexoMessageFactoryTest {

  private static final int IDS_PER_RUN = 20_000;

  @Test
  void aRestartedRegisterDoesNotReuseTheDefaultServiceIds() {
    // nexo Rule 1/5: a ServiceID the terminal has seen is refused as a Repeated Message. The
    // default ids keep no state, so a new factory (the register after a restart) must not repeat
    // the previous one's.
    Set<String> beforeRestart = mint(newFactory());
    Set<String> afterRestart = mint(newFactory());

    assertEquals(IDS_PER_RUN, beforeRestart.size(), "ids repeated within one run");
    assertEquals(IDS_PER_RUN, afterRestart.size(), "ids repeated within one run");
    afterRestart.retainAll(beforeRestart);
    assertTrue(afterRestart.isEmpty(), "ids reused after a restart: " + afterRestart);
  }

  @Test
  void defaultServiceIdsFitNexo() {
    for (String id : mint(newFactory())) {
      assertTrue(id.matches("[A-Z0-9]{10}"), id);
    }
  }

  private static NexoMessageFactory newFactory() {
    return new NexoMessageFactory("POS-LANE-3", "VictaLane-275839164", null, null, null);
  }

  private static Set<String> mint(NexoMessageFactory factory) {
    Set<String> ids = new HashSet<>();
    for (int i = 0; i < IDS_PER_RUN; i++) {
      ids.add(factory.mintServiceId(MessageCategoryType.PAYMENT));
    }
    return ids;
  }
}
