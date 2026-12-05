package com.github.tvbox.osc.ui.adapter;

import android.util.Log;
import android.view.ViewGroup;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentPagerAdapter;

import com.github.tvbox.osc.base.BaseLazyFragment;

import java.util.List;

/**
 * @user acer
 * @date 2018/12/4
 */

public class HomePageAdapter extends FragmentPagerAdapter {
    public FragmentManager fragmentManager;
    public List<BaseLazyFragment> list;

    private static final String LIFECYCLE_TAG = "QILIN_LIFECYCLE";

    private void logFragmentEvent(String event, Fragment fragment, int position) {
        Log.d(LIFECYCLE_TAG,
                "time=" + System.currentTimeMillis()
                        + " event=" + event
                        + " position=" + position
                        + " fragmentClass=" + fragment.getClass().getName()
                        + " fragmentHash=" + fragment.hashCode()
                        + " fragmentIdentity@" + Integer.toHexString(System.identityHashCode(fragment))
                        + " isAdded=" + fragment.isAdded()
                        + " isRemoving=" + fragment.isRemoving());
    }

    public HomePageAdapter(FragmentManager fm) {
        super(fm);
    }

    public HomePageAdapter(FragmentManager fm, List<BaseLazyFragment> list) {
        super(fm);
        this.fragmentManager = fm;
        this.list = list;
    }

    public void clear() {
        list.clear();
        notifyDataSetChanged();
    }

    @Override
    public Fragment getItem(int position) {
        return list.get(position);
    }

    @Override
    public int getCount() {
        return list != null ? list.size() : 0;
    }

    @Override
    public int getItemPosition(Object object) {
        return POSITION_NONE;
    }

    @Override
    public Fragment instantiateItem(ViewGroup container, int position) {
        Fragment fragment = (Fragment) super.instantiateItem(container, position);
        logFragmentEvent("instantiateItem() after super", fragment, position);

        long submittedAt = System.currentTimeMillis();
        Log.d(LIFECYCLE_TAG, "time=" + submittedAt + " event=show() submitted position=" + position
                + " fragmentIdentity@" + Integer.toHexString(System.identityHashCode(fragment)));
        fragmentManager.beginTransaction()
                .show(fragment)
                .runOnCommit(() -> {
                    Log.d(LIFECYCLE_TAG, "time=" + System.currentTimeMillis()
                            + " event=show() transaction executed; submittedAt=" + submittedAt);
                    logFragmentEvent("show() transaction complete", fragment, position);
                })
                .commitAllowingStateLoss();
        return fragment;
    }

    @Override
    public void destroyItem(ViewGroup container, int position, Object object) {
        Fragment fragment = (Fragment) object;
        logFragmentEvent("destroyItem() before remove submit", fragment, position);
        long submittedAt = System.currentTimeMillis();
        Log.d(LIFECYCLE_TAG, "time=" + submittedAt + " event=remove() submitted position=" + position
                + " fragmentIdentity@" + Integer.toHexString(System.identityHashCode(fragment)));
        fragmentManager.beginTransaction()
                .remove(fragment)
                .runOnCommit(() -> {
                    Log.d(LIFECYCLE_TAG, "time=" + System.currentTimeMillis()
                            + " event=remove() transaction executed; submittedAt=" + submittedAt);
                    logFragmentEvent("remove() transaction complete", fragment, position);
                })
                .commitAllowingStateLoss();
    }
}
