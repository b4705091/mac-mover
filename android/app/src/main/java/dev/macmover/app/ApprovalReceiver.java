package dev.macmover.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Handles the Approve / Deny buttons on a pairing notification. */
public final class ApprovalReceiver extends BroadcastReceiver {
  private static final String EXTRA_ID = "id";
  private static final String EXTRA_APPROVE = "approve";

  static Intent intent(Context context, int id, boolean approve) {
    return new Intent(context, ApprovalReceiver.class)
        .setAction("dev.macmover.APPROVAL." + id + "." + approve)
        .putExtra(EXTRA_ID, id)
        .putExtra(EXTRA_APPROVE, approve);
  }

  @Override public void onReceive(Context context, Intent intent) {
    RelayState.get(context).resolve(intent.getIntExtra(EXTRA_ID, -1), intent.getBooleanExtra(EXTRA_APPROVE, false));
  }
}
