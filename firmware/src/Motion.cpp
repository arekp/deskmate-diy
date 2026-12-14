#include "Motion.h"

#include "config.h"

void Motion::begin() {
  stillSince_ = millis();
  ESP32PWM::allocateTimer(0);
  ESP32PWM::allocateTimer(1);
  panServo_.setPeriodHertz(50);
  tiltServo_.setPeriodHertz(50);
  panServo_.attach(PIN_PAN, cfg::SERVO_MIN_US, cfg::SERVO_MAX_US);
  tiltServo_.attach(PIN_TILT, cfg::SERVO_MIN_US, cfg::SERVO_MAX_US);
  current_ = {0, 0};
  write(current_);
  markActivity();
}

void Motion::update() {
  const uint32_t now = millis();
  // Krok czasu z limitem – po dłuższej przerwie w loop() (np. zapis flash) bez skoku serwa.
  const float dt = lastUpdate_ == 0 ? 0.0f : fminf((now - lastUpdate_) / 1000.0f, 0.05f);
  lastUpdate_ = now;

  if (following_) {
    // Sprężyna bez przestrzelenia: co 20 ms część odległości, ale nie szybciej niż limit.
    const float dp = base_.pan - current_.pan;
    const float dtl = base_.tilt - current_.tilt;
    const float dist = sqrtf(dp * dp + dtl * dtl);
    if (dist < 0.05f) {
      current_ = base_;
      following_ = false;
      stillSince_ = now;
    } else if (dt > 0) {
      float easing = cfg::FOLLOW_EASING;
      float maxSpeed = followMaxSpeed_;
      if (softStart_) {
        // Po bezruchu: pierwsze ~400 ms łagodniej – bez szarpnięcia na starcie.
        const float k = constrain((now - followStart_) / static_cast<float>(cfg::SOFT_START_MS), 0.0f, 1.0f);
        easing *= 0.35f + 0.65f * k;
        maxSpeed *= 0.35f + 0.65f * k;
        if (k >= 1.0f) softStart_ = false;
      }
      float frac = 1.0f - powf(1.0f - easing, dt / 0.020f);
      float step = dist * frac;
      const float limit = maxSpeed * dt;
      if (step > limit) step = limit;
      current_.pan += dp / dist * step;
      current_.tilt += dtl / dist * step;
    }
    write(current_);
    if (following_) return;
  }

  if (moving_) {
    const uint32_t elapsed = now - segStart_;
    if (elapsed >= segDur_) {
      current_ = to_;
      moving_ = false;
      stillSince_ = now;
      holding_ = segHold_ > 0;
      holdStart_ = now;
    } else {
      const float t = ease(static_cast<float>(elapsed) / segDur_);
      current_.pan = from_.pan + (to_.pan - from_.pan) * t;
      current_.tilt = from_.tilt + (to_.tilt - from_.tilt) * t;
    }
    write(current_);
  } else if (holding_ && now - holdStart_ >= segHold_) {
    holding_ = false;
  }

  if (moving_ || holding_) return;

  if (qCount_ > 0) {
    startNext();
    return;
  }

  // Spoczynek: drobne, losowe ruchy wokół pozycji bazowej ("oddychanie").
  if (idleEnabled_ && !asleep_ && now - lastActivity_ > cfg::IDLE_DELAY_MS &&
      static_cast<int32_t>(now - nextIdleAt_) >= 0) {
    const float dp = random(-100, 101) / 100.0f * cfg::IDLE_PAN_RANGE;
    const float dt = random(-100, 101) / 100.0f * cfg::IDLE_TILT_RANGE;
    push({clamp({base_.pan + dp, base_.tilt + dt}),
          static_cast<uint16_t>(random(1200, 2600)),
          static_cast<uint16_t>(random(300, 1200))});
    nextIdleAt_ = now + random(2500, 6000);
  }
}

void Motion::lookAt(float pan, float tilt, uint16_t ms) {
  clearQueue();
  asleep_ = false;
  base_ = clamp({pan, tilt});
  moving_ = false;  // przerwij bieżący gest – sprężyna rusza z aktualnej pozycji
  holding_ = false;
  const uint32_t now = millis();
  if (!following_) {
    followStart_ = now;
    softStart_ = now - stillSince_ > cfg::SOFT_START_AFTER_MS;
  }
  following_ = true;
  // Prędkość z czasu: ~odległość / czas, z zapasem na hamowanie sprężyny; w granicach limitów.
  const float dp = base_.pan - current_.pan;
  const float dtl = base_.tilt - current_.tilt;
  const float dist = sqrtf(dp * dp + dtl * dtl);
  const float wanted = dist / (constrain(ms, 20, 5000) / 1000.0f) * 1.8f;
  followMaxSpeed_ = constrain(wanted, cfg::FOLLOW_MIN_SPEED, cfg::FOLLOW_MAX_SPEED);
  markActivity();
}

void Motion::home(uint16_t ms) { lookAt(0, 0, ms); }

bool Motion::playGesture(String name) {
  name.trim();
  name.toLowerCase();

  const Pose b = base_;
  auto k = [&](float dp, float dt, uint16_t ms, uint16_t hold = 0) {
    push({clamp({b.pan + dp, b.tilt + dt}), ms, hold});
  };

  clearQueue();
  following_ = false;
  if (name == "nod") {  // "tak"
    k(0, 12, 180);
    k(0, -6, 180);
    k(0, 10, 160);
    k(0, 0, 220);
  } else if (name == "shake") {  // "nie"
    k(15, 0, 180);
    k(-15, 0, 240);
    k(10, 0, 200);
    k(0, 0, 200);
  } else if (name == "happy") {
    k(0, 8, 150);
    k(8, 4, 150);
    k(-8, 4, 200);
    k(8, 4, 200);
    k(0, 0, 250);
  } else if (name == "sad") {
    k(0, -18, 900, 800);
    k(0, 0, 700);
  } else if (name == "curious") {
    k(10, 10, 400, 700);
    k(0, 0, 400);
  } else if (name == "sleep") {
    k(0, cfg::TILT_MIN - b.tilt, 1500);
    asleep_ = true;
  } else if (name == "wake") {
    asleep_ = false;
    k(0, 10, 400);
    k(0, 0, 400);
  } else {
    return false;
  }

  moving_ = false;
  holding_ = false;
  startNext();
  markActivity();
  return true;
}

void Motion::setIdle(bool enabled) {
  idleEnabled_ = enabled;
  markActivity();
}

bool Motion::push(const Keyframe& k) {
  if (qCount_ >= QUEUE_LEN) return false;
  queue_[(qHead_ + qCount_) % QUEUE_LEN] = k;
  qCount_++;
  return true;
}

void Motion::startNext() {
  if (qCount_ == 0) return;
  following_ = false;
  const Keyframe k = queue_[qHead_];
  qHead_ = (qHead_ + 1) % QUEUE_LEN;
  qCount_--;

  from_ = current_;
  to_ = clamp(k.pose);
  segDur_ = k.durationMs > 0 ? k.durationMs : 1;
  segHold_ = k.holdMs;
  segStart_ = millis();
  moving_ = true;
  holding_ = false;
}

void Motion::write(const Pose& p) {
  const float panSign = cfg::PAN_INVERT ? -1.0f : 1.0f;
  const float tiltSign = cfg::TILT_INVERT ? -1.0f : 1.0f;
  const int panUs = constrain(
      static_cast<int>(cfg::PAN_CENTER_US + panSign * p.pan * cfg::US_PER_DEG),
      cfg::SERVO_MIN_US, cfg::SERVO_MAX_US);
  const int tiltUs = constrain(
      static_cast<int>(cfg::TILT_CENTER_US + tiltSign * p.tilt * cfg::US_PER_DEG),
      cfg::SERVO_MIN_US, cfg::SERVO_MAX_US);
  panServo_.writeMicroseconds(panUs);
  tiltServo_.writeMicroseconds(tiltUs);
}

void Motion::markActivity() {
  lastActivity_ = millis();
  nextIdleAt_ = lastActivity_;
}

// easeInOutCubic – łagodny start i hamowanie, jak u żywego stworzenia
float Motion::ease(float t) {
  if (t < 0.5f) return 4.0f * t * t * t;
  const float f = -2.0f * t + 2.0f;
  return 1.0f - f * f * f / 2.0f;
}

Pose Motion::clamp(Pose p) {
  p.pan = constrain(p.pan, cfg::PAN_MIN, cfg::PAN_MAX);
  p.tilt = constrain(p.tilt, cfg::TILT_MIN, cfg::TILT_MAX);
  return p;
}
